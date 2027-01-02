package cn.game.games.core.dst;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;

import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.guard.ExemptionReason;
import cn.game.core.guard.GuardEnforcementMode;
import cn.game.core.guard.MailboxExecutionScope;
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.guard.RequestInvariantAuditor;
import cn.game.games.core.guard.host.HostPersistenceAndFaultAdapter;
import io.agentsop.zerobug.spi.PersistenceAndFaultSpi;
import cn.game.games.net.game.module.shop.ShopModule;
import cn.game.util.CborSnappyUtil;
import cn.game.util.ObjUtil;

/**
 * 历史版本存档二进制兼容语料库校验器（S7 核心）。
 * <p>
 * 固定读取 {@code game/src/test/resources/snapshots/} 目录下的 {@code corpus-manifest.json} 与历史版本
 * {@code *.cbor.snappy} 二进制样本：
 * <ol>
 *   <li>Fail-Closed 核验语料目录与清单非空，并比对每份二进制样本的 SHA-256 摘要防损坏；</li>
 *   <li>通过 {@link PersistenceAndFaultSpi#decodeAndVerifySnapshot} 与真实 {@link CborSnappyUtil} 冷反序列化装配 {@link Player}，
 *       验证缺省字段/新增模块自动幂等补齐且全部通过 {@code BasePlayerModule#checkModuleInvariants()}；</li>
 *   <li>逐项比对清单声明的历史关键业务语义（如商店黑市刷新次数、免费开箱计数、基础货币等），防静默丢字段或字段语义回退；</li>
 *   <li>任一样本失败统一抛出握手锁定的标准不变量码 {@link #CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN}。</li>
 * </ol>
 */
public final class SnapshotCompatCorpusVerifier {

	private static final Logger log = LoggerFactory.getLogger(SnapshotCompatCorpusVerifier.class);

	/** 第七章双轨握手约定的标准历史存档兼容破坏不变量码 */
	public static final String CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN = "SNAPSHOT_BACKWARD_COMPAT_BROKEN";

	/** 语料清单文件名 */
	public static final String MANIFEST_FILE_NAME = "corpus-manifest.json";

	private final PersistenceAndFaultSpi persistenceSpi;

	/**
	 * 构造历史存档兼容校验器。
	 *
	 * @param persistenceSpi 持久化编解码 SPI 实现
	 */
	public SnapshotCompatCorpusVerifier(PersistenceAndFaultSpi persistenceSpi) {
		this.persistenceSpi = Objects.requireNonNull(persistenceSpi, "persistenceSpi 不允许为 null");
	}

	/**
	 * 单份语料校验通过记录。
	 *
	 * @param fileName 二进制样本文件名
	 * @param schemaVersion 样本 schema 版本标识
	 * @param byteLength 样本字节长度
	 * @param sha256 实际 SHA-256 十六进制摘要
	 */
	public record VerifiedSnapshotEntry(
			String fileName,
			String schemaVersion,
			int byteLength,
			String sha256) {
	}

	/**
	 * 定位并解析默认历史快照语料目录（兼容仓库根与 {@code game/} 子模块两种运行工作目录）。
	 *
	 * @return 语料目录路径
	 */
	public static Path resolveDefaultCorpusDir() {
		List<Path> candidates = List.of(
				Path.of("game/src/test/resources/snapshots"),
				Path.of("src/test/resources/snapshots"));
		for (Path candidate : candidates) {
			if (Files.isDirectory(candidate)) {
				return candidate;
			}
		}
		throw new ArchitectureInvariantError(
				CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN,
				0L,
				"SNAPSHOT_CORPUS_DIR_MISSING: 未找到历史快照语料目录 game/src/test/resources/snapshots");
	}

	/**
	 * 校验语料目录下的全部历史二进制快照样本。
	 *
	 * @param corpusDir 语料目录
	 * @param probeBasePlayerId 探针玩家基址
	 * @return 全部校验通过的样本列表
	 */
	public List<VerifiedSnapshotEntry> verifyCorpus(Path corpusDir, long probeBasePlayerId) {
		Objects.requireNonNull(corpusDir, "corpusDir 不允许为 null");
		Path manifestPath = corpusDir.resolve(MANIFEST_FILE_NAME);
		if (!Files.isRegularFile(manifestPath)) {
			throw new ArchitectureInvariantError(
					CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN,
					probeBasePlayerId,
					"CORPUS_MANIFEST_MISSING: 缺少语料清单 " + manifestPath);
		}
		JSONObject manifest;
		try {
			manifest = JSON.parseObject(Files.readString(manifestPath, StandardCharsets.UTF_8));
		} catch (Throwable t) {
			log.error("解析历史快照语料清单失败 path={}", manifestPath, t);
			throw new ArchitectureInvariantError(
					CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN,
					probeBasePlayerId,
					"CORPUS_MANIFEST_PARSE_FAILED: path=" + manifestPath + ", err=" + t.getMessage(),
					t);
		}
		JSONArray entries = manifest != null ? manifest.getJSONArray("snapshots") : null;
		if (entries == null || entries.isEmpty()) {
			throw new ArchitectureInvariantError(
					CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN,
					probeBasePlayerId,
					"CORPUS_EMPTY: 语料清单未声明任何历史快照样本，拒绝假绿灯");
		}

		List<VerifiedSnapshotEntry> verified = new ArrayList<>(entries.size());
		java.util.Set<String> declaredFiles = new java.util.LinkedHashSet<>(entries.size());
		for (int i = 0; i < entries.size(); i++) {
			long probeId = probeBasePlayerId + i + 1L;
			Object rawEntry = entries.get(i);
			if (!(rawEntry instanceof JSONObject spec)) {
				throw new ArchitectureInvariantError(
						CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN,
						probeId,
						"CORPUS_ENTRY_INVALID_OBJECT: index=" + i + ", value=" + rawEntry);
			}
			VerifiedSnapshotEntry entry = verifySingleEntry(corpusDir, spec, probeId);
			if (!declaredFiles.add(entry.fileName())) {
				throw new ArchitectureInvariantError(
						CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN,
						probeId,
						"CORPUS_DUPLICATE_ENTRY: 语料清单存在重复样本声明 file=" + entry.fileName());
			}
			verified.add(entry);
		}
		verifyNoOrphanSnapshotFiles(corpusDir, declaredFiles, probeBasePlayerId);
		return List.copyOf(verified);
	}

	private static void verifyNoOrphanSnapshotFiles(Path corpusDir, java.util.Set<String> declaredFiles, long probeBasePlayerId) {
		try (var stream = Files.list(corpusDir)) {
			List<String> orphans = stream
					.filter(Files::isRegularFile)
					.map(p -> p.getFileName().toString())
					.filter(name -> name.endsWith(".cbor.snappy") && !declaredFiles.contains(name))
					.sorted()
					.toList();
			if (!orphans.isEmpty()) {
				throw new ArchitectureInvariantError(
						CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN,
						probeBasePlayerId,
						"CORPUS_ORPHAN_SNAPSHOT_FILE: 语料目录存在未登记在 " + MANIFEST_FILE_NAME + " 中的孤儿样本文件: " + orphans);
			}
		} catch (ArchitectureInvariantError aie) {
			throw aie;
		} catch (Throwable t) {
			throw new ArchitectureInvariantError(
					CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN,
					probeBasePlayerId,
					"CORPUS_DIR_SCAN_FAILED: path=" + corpusDir + ", err=" + t.getMessage(),
					t);
		}
	}

	/**
	 * 对单份原始二进制快照执行冷反序列化兼容校验，任何解压缩失败、装配异常或不变量违背均升级为 {@link #CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN}。
	 *
	 * @param sampleName 样本标识
	 * @param probePlayerId 探针玩家 ID
	 * @param rawBytes 历史 CBOR+Snappy 二进制快照
	 * @return 冷反序列化重建后的独立 {@link Player} 实例（供调用方做额外语义断言）
	 */
	public Player verifyRawSnapshotBytes(String sampleName, long probePlayerId, byte[] rawBytes) {
		return verifyRawSnapshotWithKeys(sampleName, probePlayerId, rawBytes).rebuiltPlayer();
	}

	private HostPersistenceAndFaultAdapter.DecodedSnapshot verifyRawSnapshotWithKeys(
			String sampleName, long probePlayerId, byte[] rawBytes) {
		try {
			if (persistenceSpi instanceof HostPersistenceAndFaultAdapter hostAdapter) {
				// 复用 HostPersistenceAndFaultAdapter 单次解压与 Player 装配，消除重复 CBOR 解压与双份重建漂移
				return hostAdapter.decodeAndRebuildSnapshot(probePlayerId, rawBytes);
			}
			persistenceSpi.decodeAndVerifySnapshot(probePlayerId, rawBytes);
			return rebuildIsolatedPlayerWithKeys(probePlayerId, rawBytes);
		} catch (ArchitectureInvariantError aie) {
			if (CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN.equals(aie.getInvariantCode())) {
				throw aie;
			}
			log.error("历史快照样本 {} 触发底层架构不变量违背 code={}", sampleName, aie.getInvariantCode(), aie);
			throw new ArchitectureInvariantError(
					CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN,
					probePlayerId,
					"sample=" + sampleName + ", innerCode=" + aie.getInvariantCode() + ", detail=" + aie.getContextSummary(),
					aie);
		} catch (Throwable t) {
			log.error("历史快照样本 {} 冷反序列化兼容校验失败", sampleName, t);
			throw new ArchitectureInvariantError(
					CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN,
					probePlayerId,
					"sample=" + sampleName + ", detail=" + t.getMessage(),
					t);
		}
	}

	private VerifiedSnapshotEntry verifySingleEntry(Path corpusDir, JSONObject spec, long probeId) {
		String fileName = spec.getString("file");
		String schemaVersion = spec.getString("schemaVersion");
		String expectedSha256 = spec.getString("sha256");
		if (fileName == null || fileName.isBlank()) {
			throw new ArchitectureInvariantError(
					CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN, probeId, "CORPUS_ENTRY_MISSING_FILE_NAME");
		}
		if (fileName.contains("/") || fileName.contains("\\") || fileName.contains("..")) {
			throw new ArchitectureInvariantError(
					CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN, probeId, "CORPUS_INVALID_FILE_PATH: " + fileName);
		}
		Path normalizedDir = corpusDir.toAbsolutePath().normalize();
		Path filePath = normalizedDir.resolve(fileName).normalize();
		if (!normalizedDir.equals(filePath.getParent())) {
			throw new ArchitectureInvariantError(
					CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN, probeId, "CORPUS_INVALID_FILE_PATH: " + fileName);
		}
		if (!Files.isRegularFile(filePath)) {
			throw new ArchitectureInvariantError(
					CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN, probeId, "CORPUS_SNAPSHOT_FILE_MISSING: " + filePath);
		}

		byte[] rawBytes;
		try {
			rawBytes = Files.readAllBytes(filePath);
		} catch (Throwable t) {
			log.error("读取历史快照样本失败 path={}", filePath, t);
			throw new ArchitectureInvariantError(
					CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN, probeId, "CORPUS_READ_FAILED: " + fileName, t);
		}
		if (spec.containsKey("byteLength")) {
			long declaredLength;
			try {
				declaredLength = requireLongSemantic(spec, "byteLength");
			} catch (Throwable t) {
				throw new ArchitectureInvariantError(
						CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN, probeId,
						"CORPUS_BYTE_LENGTH_INVALID: file=" + fileName + ", detail=" + t.getMessage(), t);
			}
			if (declaredLength != rawBytes.length) {
				throw new ArchitectureInvariantError(
						CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN, probeId,
						"CORPUS_BYTE_LENGTH_MISMATCH: file=" + fileName + ", expected=" + declaredLength + ", actual=" + rawBytes.length);
			}
		}
		String actualSha256 = sha256Hex(rawBytes);
		if (expectedSha256 == null || expectedSha256.isBlank()) {
			throw new ArchitectureInvariantError(
					CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN,
					probeId,
					"CORPUS_SHA256_MISSING: file=" + fileName + " 缺少必填 sha256 完整性摘要");
		}
		if (!expectedSha256.equalsIgnoreCase(actualSha256)) {
			throw new ArchitectureInvariantError(
					CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN,
					probeId,
					"CORPUS_SHA256_MISMATCH: file=" + fileName + ", expected=" + expectedSha256 + ", actual=" + actualSha256);
		}

		Object rawSemantics = spec.get("expectedSemantics");
		if (rawSemantics != null && !(rawSemantics instanceof JSONObject)) {
			throw new ArchitectureInvariantError(
					CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN,
					probeId,
					"CORPUS_EXPECTED_SEMANTICS_INVALID_TYPE: file=" + fileName + ", actualType=" + rawSemantics.getClass().getName());
		}
		HostPersistenceAndFaultAdapter.DecodedSnapshot decoded = verifyRawSnapshotWithKeys(fileName, probeId, rawBytes);
		try {
			verifySemanticExpectations(fileName, probeId, decoded.rebuiltPlayer(), decoded.rawDecodedModuleKeys(), (JSONObject) rawSemantics);
		} finally {
			try {
				decoded.rebuiltPlayer().cancelAllTimer();
			} catch (Throwable ignored) {
				// 忽略探测实例定时器清理异常
			}
		}
		return new VerifiedSnapshotEntry(fileName, schemaVersion != null ? schemaVersion : "unknown", rawBytes.length, actualSha256);
	}

	private static final java.util.Set<String> SUPPORTED_SEMANTIC_KEYS = java.util.Set.of(
			"expectedFreeOpenBoxCount",
			"expectedHeishiShopId",
			"expectedHeishiRefreshTimes",
			"expectedMinGold",
			"expectedMinDiamond",
			"expectedMinModuleCount",
			"expectedRequiredModules");

	private static void verifySemanticExpectations(
			String fileName,
			long probeId,
			Player rebuilt,
			java.util.Set<String> rawDecodedModuleKeys,
			JSONObject expected) {
		// Fail-Closed：拒绝缺失或空 expectedSemantics 静默通过（防止空清单逃逸回归校验）
		if (expected == null || expected.isEmpty()) {
			throw new ArchitectureInvariantError(
					CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN,
					probeId,
					"CORPUS_EXPECTED_SEMANTICS_MISSING: file=" + fileName + " 缺少必填 expectedSemantics 业务语义断言");
		}
		for (String key : expected.keySet()) {
			if (!SUPPORTED_SEMANTIC_KEYS.contains(key)) {
				throw new ArchitectureInvariantError(
						CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN,
						probeId,
						"UNSUPPORTED_SEMANTIC_KEY: file=" + fileName + ", unknownKey=" + key
								+ ", supported=" + SUPPORTED_SEMANTIC_KEYS);
			}
		}
		int rawDecodedModuleCount = rawDecodedModuleKeys.size();
		try {
			MailboxExecutionScope.callWithEntity(probeId, () -> {
				ShopModule shopModule = rebuilt.getShopModule();
				if (shopModule == null) {
					throw new IllegalStateException("反序列化后缺少 ShopModule");
				}
				if (expected.containsKey("expectedFreeOpenBoxCount")) {
					int expBoxCount = requireIntSemantic(expected, "expectedFreeOpenBoxCount");
					if (shopModule.getFreeOpenBoxCount() != expBoxCount) {
						throw new IllegalStateException("ShopModule.freeOpenBoxCount 语义回退: expected="
								+ expBoxCount + ", actual=" + shopModule.getFreeOpenBoxCount());
					}
				}
				boolean hasHeishiShopId = expected.containsKey("expectedHeishiShopId");
				boolean hasHeishiTimes = expected.containsKey("expectedHeishiRefreshTimes");
				if (hasHeishiShopId != hasHeishiTimes) {
					throw new IllegalStateException(
							"INCOMPLETE_HEISHI_SEMANTIC_PAIR: expectedHeishiShopId 与 expectedHeishiRefreshTimes 必须成对声明");
				}
				if (hasHeishiShopId) {
					int shopId = requireIntSemantic(expected, "expectedHeishiShopId");
					int expTimes = requireIntSemantic(expected, "expectedHeishiRefreshTimes");
					int actualTimes = shopModule.getHeishiRefreshTimesMap().getValue(shopId);
					if (actualTimes != expTimes) {
						throw new IllegalStateException("ShopModule.heishiRefreshTimesMap[" + shopId
								+ "] 语义回退: expected=" + expTimes + ", actual=" + actualTimes);
					}
				}
				if (expected.containsKey("expectedMinGold")) {
					long expMinGold = requireLongSemantic(expected, "expectedMinGold");
					long actualGold = rebuilt.getCurrencyModule().getCount(cn.game.protocol.generated.enume.Asset.gold.ID);
					if (actualGold < expMinGold) {
						throw new IllegalStateException("CurrencyModule.gold 语义回退: expectedMin="
								+ expMinGold + ", actual=" + actualGold);
					}
				}
				if (expected.containsKey("expectedMinDiamond")) {
					long expMinDiamond = requireLongSemantic(expected, "expectedMinDiamond");
					long actualDiamond = rebuilt.getCurrencyModule().getCount(cn.game.protocol.generated.enume.Asset.diamond.ID);
					if (actualDiamond < expMinDiamond) {
						throw new IllegalStateException("CurrencyModule.diamond 语义回退: expectedMin="
								+ expMinDiamond + ", actual=" + actualDiamond);
					}
				}
				if (expected.containsKey("expectedMinModuleCount")) {
					int minModules = requireIntSemantic(expected, "expectedMinModuleCount");
					// 统计原始 CBOR 快照中真实反序列化出的模块数（而非 Player 构造器默认 newInstance() 补齐后的总数）
					if (rawDecodedModuleCount < minModules) {
						throw new IllegalStateException("原始快照反序列化模块数不足: expectedMin="
								+ minModules + ", actualRawDecoded=" + rawDecodedModuleCount);
					}
				}
				if (expected.containsKey("expectedRequiredModules")) {
					Object rawReq = expected.get("expectedRequiredModules");
					if (!(rawReq instanceof JSONArray reqModules)) {
						throw new IllegalStateException("expectedRequiredModules 必须为 JSON 数组，actual=" + rawReq);
					}
					if (reqModules == null || reqModules.isEmpty()) {
						throw new IllegalStateException("expectedRequiredModules 不允许为空数组");
					}
					for (int idx = 0; idx < reqModules.size(); idx++) {
						String req = reqModules.getString(idx);
						if (req == null || req.isBlank()) {
							throw new IllegalStateException("expectedRequiredModules 包含空模块名");
						}
						boolean found = false;
						for (String decodedKey : rawDecodedModuleKeys) {
							if (decodedKey.equals(req) || decodedKey.endsWith("." + req)) {
								found = true;
								break;
							}
						}
						if (!found) {
							throw new IllegalStateException("原始 CBOR 快照缺少必需模块: required=" + req
									+ ", actualModules=" + rawDecodedModuleKeys);
						}
					}
				}
				return null;
			});
		} catch (Throwable t) {
			log.error("历史快照语义对账失败 file={}", fileName, t);
			throw new ArchitectureInvariantError(
					CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN,
					probeId,
					"SEMANTIC_REGRESSION: file=" + fileName + ", detail=" + t.getMessage(),
					t);
		}
	}

	private static int requireIntSemantic(JSONObject expected, String key) {
		java.math.BigDecimal bd = requireExactIntegralDecimal(expected, key, "int");
		try {
			return bd.intValueExact();
		} catch (ArithmeticException e) {
			throw new IllegalStateException("INVALID_NUMERIC_SEMANTIC: key=" + key + ", value=" + bd + " 超出 int 精确范围", e);
		}
	}

	private static long requireLongSemantic(JSONObject expected, String key) {
		java.math.BigDecimal bd = requireExactIntegralDecimal(expected, key, "long");
		try {
			return bd.longValueExact();
		} catch (ArithmeticException e) {
			throw new IllegalStateException("INVALID_NUMERIC_SEMANTIC: key=" + key + ", value=" + bd + " 超出 long 精确范围", e);
		}
	}

	private static java.math.BigDecimal requireExactIntegralDecimal(JSONObject expected, String key, String targetType) {
		Object raw = expected.get(key);
		if (!(raw instanceof Number num)) {
			throw new IllegalStateException("INVALID_NUMERIC_SEMANTIC: key=" + key + ", expected " + targetType + " Number, actual=" + raw);
		}
		if (num instanceof java.math.BigDecimal bd) {
			return bd;
		}
		if (num instanceof java.math.BigInteger bi) {
			return new java.math.BigDecimal(bi);
		}
		if (num instanceof Byte || num instanceof Short || num instanceof Integer || num instanceof Long) {
			return java.math.BigDecimal.valueOf(num.longValue());
		}
		double d = num.doubleValue();
		if (!Double.isFinite(d)) {
			throw new IllegalStateException("INVALID_NUMERIC_SEMANTIC: key=" + key + ", non-finite value=" + raw);
		}
		return java.math.BigDecimal.valueOf(d);
	}

	private static HostPersistenceAndFaultAdapter.DecodedSnapshot rebuildIsolatedPlayerWithKeys(
			long probePlayerId, byte[] rawBytes) throws Exception {
		// 单次 CBOR+Snappy 解压并严格校验根 Map 契约（与 HostPersistenceAndFaultAdapter#decodeAndRebuildSnapshot 口径完全一致）
		Object rawObj = CborSnappyUtil.decompress(rawBytes, Object.class);
		if (!(rawObj instanceof java.util.Map<?, ?> rawMap) || rawMap.isEmpty()) {
			throw new IllegalStateException("快照根对象必须为非空模块 Map: " + (rawObj != null ? rawObj.getClass().getName() : "null"));
		}
		List<Class<? extends BasePlayerModule>> decodedModuleClasses = new ArrayList<>(rawMap.size());
		java.util.Set<String> keys = new java.util.LinkedHashSet<>(rawMap.size());
		for (java.util.Map.Entry<?, ?> entry : rawMap.entrySet()) {
			Object key = entry.getKey();
			Object val = entry.getValue();
			if (!(key instanceof String keyStr) || keyStr.isBlank()) {
				throw new IllegalStateException("SNAPSHOT_INVALID_MODULE_KEY: 快照模块键必须为非空字符串，actual=" + key);
			}
			if (!(val instanceof BasePlayerModule mod)) {
				throw new IllegalStateException("SNAPSHOT_INVALID_MODULE_VALUE: 模块键 '" + keyStr + "' 的值不是 BasePlayerModule，actual="
						+ (val != null ? val.getClass().getName() : "null"));
			}
			String fullName = mod.getClass().getName();
			if (!keyStr.equals(fullName)) {
				throw new IllegalStateException("SNAPSHOT_MODULE_KEY_MISMATCH: 模块键 '" + keyStr + "' 与实际全限定类名 '" + fullName + "' 不匹配");
			}
			decodedModuleClasses.add(mod.getClass());
			keys.add(keyStr);
		}
		Player rebuiltPlayer = MailboxExecutionScope.callWithEntity(probePlayerId, () -> {
			PlayerData data = new PlayerData();
			ObjUtil.setDefaultValue(data);
			data.setPlayerId(probePlayerId);
			data.setUid(probePlayerId);
			data.setAccountId("compat_probe_" + probePlayerId);
			data.setName("CompatProbe_" + probePlayerId);
			String srvId = cn.game.core.base.ServerContext.getInstance().getServerId();
			data.setServerId(srvId != null && !srvId.isBlank() ? srvId : "1");
			String nowStr = cn.game.util.DateUtil.getStringDate();
			data.setCreateDate(nowStr);
			data.setLoginDate(nowStr);
			data.setRefreshDay(cn.game.util.DateUtil.getDay());
			data.setRefreshWeek(cn.game.util.DateUtil.getWeek());
			data.setRefreshMonth(cn.game.util.DateUtil.getMonth());
			data.setModules(rawBytes.clone());

			Player rebuilt = MailboxExecutionScope.callWithExemption(
					ExemptionReason.INIT_AND_LOAD, () -> new Player(data));
			boolean succeeded = false;
			try {
				for (Class<? extends BasePlayerModule> modClass : decodedModuleClasses) {
					if (rebuilt.getModule(modClass) == null) {
						throw new IllegalStateException(
								"SNAPSHOT_UNREGISTERED_MODULE_CLASS: 历史快照模块未注册到当前 Player 运行时: " + modClass.getName());
					}
				}
				MailboxExecutionScope.runWithExemption(ExemptionReason.INIT_AND_LOAD, () -> {
					List<BasePlayerModule> modules = rebuilt.getModuleSorted();
					if (modules != null) {
						for (BasePlayerModule m : modules) {
							if (m != null && !m.getClass().getName().contains("Test$")) {
								m.initFromDbAfter();
							}
						}
					}
				});
				RequestInvariantAuditor.verifyModuleInvariants(
						rebuilt, GuardEnforcementMode.FAIL_FAST, "CORPUS_REBUILD_CHECK", 0);
				succeeded = true;
				return rebuilt;
			} finally {
				if (!succeeded) {
					try {
						rebuilt.cancelAllTimer();
					} catch (Throwable ignored) {
						// 忽略失败路径探测实例定时器清理异常
					}
				}
			}
		});
		return new HostPersistenceAndFaultAdapter.DecodedSnapshot(
				rebuiltPlayer, java.util.Collections.unmodifiableSet(keys));
	}

	/**
	 * 计算字节数组的 SHA-256 小写十六进制摘要。
	 *
	 * @param bytes 字节数组
	 * @return 64 位小写 SHA-256 字符串
	 */
	public static String sha256Hex(byte[] bytes) {
		try {
			MessageDigest md = MessageDigest.getInstance("SHA-256");
			return HexFormat.of().formatHex(md.digest(bytes));
		} catch (Exception e) {
			log.error("计算 SHA-256 摘要失败", e);
			throw new IllegalStateException("SHA-256 不可用", e);
		}
	}
}
