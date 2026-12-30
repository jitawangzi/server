package cn.game.games.core.guard.arch;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 静态架构门禁冻结基线加载与棘轮比对器。
 * 严格校验 JSON Schema、禁止重复键、未知字段、通配符与空理由；运行期只读比对，绝不自动扩容写回基线文件。
 */
public final class FrozenBaselineStore {

	private static final Logger log = LoggerFactory.getLogger(FrozenBaselineStore.class);
	private static final ObjectMapper MAPPER = new ObjectMapper()
			.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
			.enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
	/** 当前受支持的基线 Schema 版本 */
	public static final String EXPECTED_SCHEMA_VERSION = "1.0";
	private static final Set<String> ALLOWED_ROOT_FIELDS = Set.of("schemaVersion", "entries", "approvedExempts");
	private static final Set<String> ALLOWED_ENTRY_FIELDS = Set.of(
			"ruleId", "ownerClass", "memberSignature", "targetSymbol", "maxAllowedCount", "reason");
	private static final Set<String> ALLOWED_EXEMPT_FIELDS = Set.of(
			"ownerClass", "memberSignature", "reason", "rules");

	/** 按精确指纹键索引的冻结基线条目 */
	private final Map<String, BaselineEntry> entriesByKey;
	/** 基线中已备案的合法豁免映射：{@code ownerClass|memberSignature} -> 已批准的规则名集合 */
	private final Map<String, Set<String>> approvedExemptRulesByKey;
	/** 基线中已备案的合法豁免完整条目列表（供导出时原样保留） */
	private final List<ApprovedExemptEntry> approvedExemptEntries;

	private FrozenBaselineStore(
			Map<String, BaselineEntry> entriesByKey,
			Map<String, Set<String>> approvedExemptRulesByKey,
			List<ApprovedExemptEntry> approvedExemptEntries) {
		this.entriesByKey = entriesByKey;
		Map<String, Set<String>> copy = new LinkedHashMap<>();
		for (Map.Entry<String, Set<String>> entry : approvedExemptRulesByKey.entrySet()) {
			copy.put(entry.getKey(), Collections.unmodifiableSet(new LinkedHashSet<>(entry.getValue())));
		}
		this.approvedExemptRulesByKey = Collections.unmodifiableMap(copy);
		this.approvedExemptEntries = List.copyOf(approvedExemptEntries);
	}

	/**
	 * 从磁盘文件路径加载并强校验冻结基线 JSON。
	 *
	 * @param path 基线文件路径
	 * @return 已校验的冻结基线仓库
	 */
	public static FrozenBaselineStore load(Path path) {
		if (path == null || !Files.isRegularFile(path)) {
			throw new IllegalStateException("静态架构冻结基线文件不存在: " + path);
		}
		try (InputStream is = Files.newInputStream(path)) {
			return parseAndValidate(is, path.toString());
		} catch (IOException e) {
			log.warn("读取静态架构冻结基线失败 path={}", path, e);
			throw new IllegalStateException("读取静态架构冻结基线失败: " + path, e);
		}
	}

	/**
	 * 从测试类路径资源加载并强校验冻结基线 JSON。
	 *
	 * @param resourcePath 资源路径（如 {@code arch-guard-baseline.json}）
	 * @return 已校验的冻结基线仓库
	 */
	public static FrozenBaselineStore loadFromClasspath(String resourcePath) {
		ClassLoader loader = FrozenBaselineStore.class.getClassLoader();
		try (InputStream is = loader.getResourceAsStream(resourcePath)) {
			if (is == null) {
				throw new IllegalStateException("类路径下未找到静态架构冻结基线资源: " + resourcePath);
			}
			return parseAndValidate(is, resourcePath);
		} catch (IOException e) {
			log.warn("读取类路径静态架构冻结基线失败 resource={}", resourcePath, e);
			throw new IllegalStateException("读取类路径静态架构冻结基线失败: " + resourcePath, e);
		}
	}

	private static FrozenBaselineStore parseAndValidate(InputStream is, String source) {
		JsonNode root;
		try {
			root = MAPPER.readTree(is);
		} catch (IOException e) {
			log.warn("解析静态架构冻结基线 JSON 失败 source={}", source, e);
			throw new IllegalStateException("静态架构冻结基线 JSON 语法损坏: " + source, e);
		}
		if (root == null || !root.isObject()) {
			throw new IllegalStateException("静态架构冻结基线根节点必须为 JSON 对象: " + source);
		}
		rejectUnknownFields(root, ALLOWED_ROOT_FIELDS, "root", -1, source);
		JsonNode versionNode = root.get("schemaVersion");
		if (versionNode == null || !versionNode.isTextual() || !EXPECTED_SCHEMA_VERSION.equals(versionNode.asText())) {
			throw new IllegalStateException("静态架构冻结基线 schemaVersion 非法: " + versionNode + ", source=" + source);
		}
		JsonNode entriesNode = root.get("entries");
		if (entriesNode == null || !entriesNode.isArray()) {
			throw new IllegalStateException("静态架构冻结基线缺少 entries 数组: " + source);
		}
		Map<String, BaselineEntry> map = new LinkedHashMap<>();
		for (int i = 0; i < entriesNode.size(); i++) {
			JsonNode item = entriesNode.get(i);
			if (item == null || !item.isObject()) {
				throw new IllegalStateException("静态架构冻结基线条目不是对象 index=" + i);
			}
			rejectUnknownFields(item, ALLOWED_ENTRY_FIELDS, "entries", i, source);
			GuardRuleId ruleId;
			try {
				ruleId = GuardRuleId.valueOf(item.path("ruleId").asText(""));
			} catch (IllegalArgumentException e) {
				log.warn("静态架构冻结基线包含未知 ruleId index={}", i, e);
				throw new IllegalStateException("静态架构冻结基线包含未知 ruleId index=" + i, e);
			}
			String ownerClass = requireNonBlankNoWildcard(item, "ownerClass", i);
			String memberSignature = requireNonBlankNoWildcard(item, "memberSignature", i);
			String targetSymbol = requireNonBlank(item, "targetSymbol", i);
			if (ownerClass.contains("|") || memberSignature.contains("|") || targetSymbol.contains("|")) {
				throw new IllegalStateException("静态架构冻结基线 entries 指纹字段禁止包含 '|' 分隔符 index=" + i);
			}
			if (targetSymbol.startsWith("INVALID_EXEMPT:")) {
				throw new IllegalStateException("静态架构冻结基线严禁冻结非法豁免注解 INVALID_EXEMPT index=" + i
						+ ", ownerClass=" + ownerClass + ", targetSymbol=" + targetSymbol);
			}
			String reason = requireNonBlank(item, "reason", i);
			if (ArchitectureBytecodeScanner.isWeakExemptReason(reason)) {
				throw new IllegalStateException("静态架构冻结基线 entries reason 至少 10 个有效字符且禁止占位套话 index=" + i);
			}
			JsonNode countNode = item.get("maxAllowedCount");
			if (countNode == null || !countNode.isIntegralNumber() || !countNode.canConvertToInt() || countNode.intValue() < 1) {
				throw new IllegalStateException("静态架构冻结基线 maxAllowedCount 必须为 >= 1 的整数 index=" + i);
			}
			int maxAllowed = countNode.intValue();
			BaselineEntry entry = new BaselineEntry(ruleId, ownerClass, memberSignature, targetSymbol, maxAllowed, reason);
			if (map.putIfAbsent(entry.fingerprintKey(), entry) != null) {
				throw new IllegalStateException("静态架构冻结基线存在重复指纹键: " + entry.fingerprintKey());
			}
		}
		Map<String, Set<String>> approvedExemptRules = new LinkedHashMap<>();
		List<ApprovedExemptEntry> approvedExemptEntries = new ArrayList<>();
		JsonNode exemptsNode = root.get("approvedExempts");
		if (exemptsNode == null || !exemptsNode.isArray()) {
			throw new IllegalStateException("静态架构冻结基线缺少 approvedExempts 数组或类型非法: " + source);
		}
		for (int i = 0; i < exemptsNode.size(); i++) {
			JsonNode item = exemptsNode.get(i);
			if (item == null || !item.isObject()) {
				throw new IllegalStateException("静态架构冻结基线 approvedExempts 条目不是对象 index=" + i);
			}
			rejectUnknownFields(item, ALLOWED_EXEMPT_FIELDS, "approvedExempts", i, source);
			String ownerClass = requireNonBlankNoWildcard(item, "ownerClass", i);
			String memberSignature = requireNonBlankNoWildcard(item, "memberSignature", i);
			if (ownerClass.contains("|") || memberSignature.contains("|")) {
				throw new IllegalStateException("静态架构冻结基线 approvedExempts 键禁止包含 '|' 分隔符 index=" + i);
			}
			String reason = requireNonBlank(item, "reason", i);
			if (ArchitectureBytecodeScanner.isWeakExemptReason(reason)) {
				throw new IllegalStateException("静态架构冻结基线 approvedExempts reason 至少 10 个有效字符且禁止占位套话 index=" + i);
			}
			JsonNode rulesNode = item.get("rules");
			if (rulesNode == null || !rulesNode.isArray() || rulesNode.isEmpty()) {
				throw new IllegalStateException("静态架构冻结基线 approvedExempts rules 必须为非空数组 index=" + i);
			}
			Set<String> allowedRules = new LinkedHashSet<>();
			for (int j = 0; j < rulesNode.size(); j++) {
				JsonNode ruleNode = rulesNode.get(j);
				if (ruleNode == null || !ruleNode.isTextual() || ruleNode.asText().trim().isBlank()) {
					throw new IllegalStateException("静态架构冻结基线 approvedExempts rules 元素不能为空 index=" + i + ", ruleIndex=" + j);
				}
				String ruleName = ruleNode.asText().trim();
				if (ruleName.contains("*")) {
					throw new IllegalStateException("静态架构冻结基线 approvedExempts rules 禁止通配符 index=" + i + ", value=" + ruleName);
				}
				if (!ArchitectureBytecodeScanner.KNOWN_EXEMPT_RULES.contains(ruleName)) {
					throw new IllegalStateException("静态架构冻结基线 approvedExempts rules 包含未知规则 index=" + i + ", value=" + ruleName);
				}
				if (!allowedRules.add(ruleName)) {
					throw new IllegalStateException("静态架构冻结基线 approvedExempts rules 存在重复项 index=" + i + ", value=" + ruleName);
				}
			}
			String allowKey = ownerClass + "|" + memberSignature;
			if (approvedExemptRules.putIfAbsent(allowKey, allowedRules) != null) {
				throw new IllegalStateException("静态架构冻结基线 approvedExempts 存在重复键: " + allowKey);
			}
			approvedExemptEntries.add(new ApprovedExemptEntry(ownerClass, memberSignature, List.copyOf(allowedRules), reason));
		}
		return new FrozenBaselineStore(map, approvedExemptRules, approvedExemptEntries);
	}

	private static void rejectUnknownFields(JsonNode node, Set<String> allowed, String scope, int index, String source) {
		Iterator<String> fieldNames = node.fieldNames();
		while (fieldNames.hasNext()) {
			String fieldName = fieldNames.next();
			if (!allowed.contains(fieldName)) {
				throw new IllegalStateException("静态架构冻结基线包含未知字段 scope=" + scope
						+ (index >= 0 ? ", index=" + index : "")
						+ ", field=" + fieldName + ", source=" + source);
			}
		}
	}

	private static String requireNonBlankNoWildcard(JsonNode node, String field, int index) {
		String value = requireNonBlank(node, field, index);
		if (value.contains("*")) {
			throw new IllegalStateException("静态架构冻结基线禁止通配符 field=" + field + ", index=" + index + ", value=" + value);
		}
		return value;
	}

	private static String requireNonBlank(JsonNode node, String field, int index) {
		JsonNode fieldNode = node.get(field);
		if (fieldNode == null || !fieldNode.isTextual() || fieldNode.asText().trim().isBlank()) {
			throw new IllegalStateException("静态架构冻结基线字段缺失或为空白 field=" + field + ", index=" + index);
		}
		return fieldNode.asText().trim();
	}

	/**
	 * 获取基线条目只读视图。
	 *
	 * @return 条目列表
	 */
	public List<BaselineEntry> getEntries() {
		return List.copyOf(entriesByKey.values());
	}

	/**
	 * 获取基线中已备案的合法豁免 {@code ownerClass|memberSignature} 只读集合。
	 *
	 * @return 已备案豁免键集合
	 */
	public Set<String> getApprovedExemptAllowlist() {
		return approvedExemptRulesByKey.keySet();
	}

	/**
	 * 获取基线中已备案且绑定规则集合的合法豁免只读映射。
	 *
	 * @return {@code ownerClass|memberSignature} -> 已批准规则名集合
	 */
	public Map<String, Set<String>> getApprovedExemptRulesByKey() {
		return approvedExemptRulesByKey;
	}

	/**
	 * 获取基线中已备案的合法豁免完整条目只读列表。
	 *
	 * @return 合法豁免条目列表
	 */
	public List<ApprovedExemptEntry> getApprovedExemptEntries() {
		return approvedExemptEntries;
	}

	/**
	 * 对实测违规列表执行「只减不增」棘轮比对。
	 *
	 * @param actualViolations 当次扫描检出的全部违规
	 * @return 比对结果（含超限新增违规列表与可收紧基线提示列表）
	 */
	public ComparisonResult compare(List<ArchViolation> actualViolations) {
		Map<String, Integer> actualCounts = new java.util.TreeMap<>();
		Map<String, ArchViolation> sampleByKey = new HashMap<>();
		if (actualViolations != null) {
			for (ArchViolation violation : actualViolations) {
				String key = violation.fingerprintKey();
				actualCounts.merge(key, 1, Integer::sum);
				sampleByKey.putIfAbsent(key, violation);
			}
		}

		List<ViolationExcess> newViolations = new ArrayList<>();
		for (Map.Entry<String, Integer> entry : actualCounts.entrySet()) {
			String key = entry.getKey();
			int actual = entry.getValue();
			BaselineEntry baseline = entriesByKey.get(key);
			int allowed = baseline != null ? baseline.maxAllowedCount() : 0;
			if (actual > allowed) {
				newViolations.add(new ViolationExcess(sampleByKey.get(key), actual, allowed));
			}
		}

		List<ShrinkableEntry> shrinkable = new ArrayList<>();
		for (BaselineEntry baseline : entriesByKey.values()) {
			int actual = actualCounts.getOrDefault(baseline.fingerprintKey(), 0);
			if (actual < baseline.maxAllowedCount()) {
				ShrinkableEntry item = new ShrinkableEntry(baseline, actual);
				shrinkable.add(item);
				if (actual == 0) {
					log.warn("[ARCH_BASELINE_ZERO] 冻结基线条目已完全清零，建议尽快从基线移除 ruleId={} ownerClass={} member={} target={} allowed={}",
							baseline.ruleId(), baseline.ownerClass(), baseline.memberSignature(),
							baseline.targetSymbol(), baseline.maxAllowedCount());
				} else {
					log.info("[ARCH_BASELINE_SHRINKABLE] ruleId={} ownerClass={} member={} target={} allowed={} actual={}",
							baseline.ruleId(), baseline.ownerClass(), baseline.memberSignature(),
							baseline.targetSymbol(), baseline.maxAllowedCount(), actual);
				}
			}
		}
		return new ComparisonResult(newViolations, shrinkable);
	}

	/**
	 * 执行单向不可逆的冻结基线棘轮收紧并写回指定 JSON 文件：
	 * <ul>
	 *   <li>若任何规则计数超出当前基线（{@code actual > maxAllowedCount}），立即抛出 {@link IllegalStateException} 严禁反向扩容；</li>
	 *   <li>若历史违例已彻底清零（{@code actual == 0}），直接从 {@code entries} 中物理移除，防止空配额被后续新违例借壳复用；</li>
	 *   <li>若历史违例部分减少（{@code 0 < actual < maxAllowedCount}），将 {@code maxAllowedCount} 单向收紧至 {@code actual}。</li>
	 * </ul>
	 *
	 * @param actualViolations 最新全量字节码扫描检出的违规集合
	 * @param outputPath 写回的目标基线 JSON 路径
	 * @return 收紧结果统计摘要
	 */
	public RatchetTightenResult tightenToActual(List<ArchViolation> actualViolations, Path outputPath) {
		java.util.Objects.requireNonNull(outputPath, "outputPath must not be null");
		ComparisonResult check = compare(actualViolations);
		if (check.hasNewViolations()) {
			ViolationExcess first = check.newViolations().get(0);
			throw new IllegalStateException("RATCHET_EXPANSION_FORBIDDEN: 存在超出冻结基线的新增违规，严禁在收紧棘轮时反向扩容 key="
					+ first.violation().fingerprintKey() + ", actual=" + first.actualCount()
					+ ", allowed=" + first.maxAllowedCount());
		}
		Map<String, Integer> actualCounts = new java.util.TreeMap<>();
		if (actualViolations != null) {
			for (ArchViolation v : actualViolations) {
				actualCounts.merge(v.fingerprintKey(), 1, Integer::sum);
			}
		}
		List<Map<String, Object>> tightenedEntries = new ArrayList<>();
		int removedZeroCount = 0;
		int loweredCount = 0;
		for (BaselineEntry entry : entriesByKey.values()) {
			int actual = actualCounts.getOrDefault(entry.fingerprintKey(), 0);
			if (actual <= 0) {
				removedZeroCount++;
				continue;
			}
			if (actual < entry.maxAllowedCount()) {
				loweredCount++;
			}
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("ruleId", entry.ruleId().name());
			item.put("ownerClass", entry.ownerClass());
			item.put("memberSignature", entry.memberSignature());
			item.put("targetSymbol", entry.targetSymbol());
			item.put("maxAllowedCount", actual);
			item.put("reason", entry.reason());
			tightenedEntries.add(item);
		}
		List<Map<String, Object>> exemptList = new ArrayList<>();
		for (ApprovedExemptEntry ex : approvedExemptEntries) {
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("ownerClass", ex.ownerClass());
			item.put("memberSignature", ex.memberSignature());
			item.put("rules", ex.rules());
			item.put("reason", ex.reason());
			exemptList.add(item);
		}
		Map<String, Object> root = new LinkedHashMap<>();
		root.put("schemaVersion", EXPECTED_SCHEMA_VERSION);
		root.put("entries", tightenedEntries);
		root.put("approvedExempts", exemptList);

		try {
			if (outputPath.getParent() != null) {
				Files.createDirectories(outputPath.getParent());
			}
			String json = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n";
			Files.writeString(outputPath, json, java.nio.charset.StandardCharsets.UTF_8);
			// 写回后立即重新执行 Schema 与严格字段校验，保证产物 100% 合规
			load(outputPath);
		} catch (IOException e) {
			log.warn("写入收紧后的静态架构冻结基线失败 path={}", outputPath, e);
			throw new IllegalStateException("写入收紧后的静态架构冻结基线失败: " + outputPath, e);
		}
		return new RatchetTightenResult(
				entriesByKey.size(),
				tightenedEntries.size(),
				removedZeroCount,
				loweredCount);
	}

	/**
	 * 命令行入口：扫描全工程 5 模块真实字节码并对目标 {@code arch-guard-baseline.json} 执行单向棘轮收紧。
	 *
	 * @param args 可选参数：第一个参数为仓库根目录路径
	 */
	public static void main(String[] args) {
		Path repoRoot = (args != null && args.length > 0 && !args[0].isBlank())
				? Path.of(args[0]).toAbsolutePath().normalize()
				: Path.of(".").toAbsolutePath().normalize();
		Path baselinePath = repoRoot.resolve("game/src/test/resources/arch-guard-baseline.json");
		FrozenBaselineStore store = load(baselinePath);
		List<ArchViolation> actual = ArchitectureBytecodeScanner.scanDefaultModules(
				repoRoot, store.getApprovedExemptRulesByKey());
		RatchetTightenResult result = store.tightenToActual(actual, baselinePath);
		log.info("ARCH_BASELINE_TIGHTENED: before={} after={} removedZero={} lowered={}",
				result.entriesBefore(), result.entriesAfter(),
				result.removedZeroEntries(), result.loweredEntries());
	}

	/**
	 * 棘轮单向收紧执行统计摘要。
	 *
	 * @param entriesBefore 收紧前条目总数
	 * @param entriesAfter 收紧后条目总数
	 * @param removedZeroEntries 因违例清零被彻底移除的条目数
	 * @param loweredEntries 因违例减少被下调配额的条目数
	 */
	public record RatchetTightenResult(
			int entriesBefore,
			int entriesAfter,
			int removedZeroEntries,
			int loweredEntries) {
	}

	/**
	 * 冻结基线单条记录。
	 *
	 * @param ruleId 规则标识
	 * @param ownerClass 精确类全限定名
	 * @param memberSignature 成员签名
	 * @param targetSymbol 目标符号
	 * @param maxAllowedCount 最大允许历史出现次数（大于等于 1）
	 * @param reason 冻结原因
	 */
	public record BaselineEntry(
			GuardRuleId ruleId,
			String ownerClass,
			String memberSignature,
			String targetSymbol,
			int maxAllowedCount,
			String reason) {

		/**
		 * 生成用于基线精确匹配的四元组唯一指纹键。
		 *
		 * @return 指纹键字符串
		 */
		public String fingerprintKey() {
			return ruleId.name() + "|" + ownerClass + "|" + memberSignature + "|" + targetSymbol;
		}
	}

	/**
	 * 冻结基线已批准豁免条目。
	 *
	 * @param ownerClass 精确类全限定名
	 * @param memberSignature 成员签名或 {@code <class>}
	 * @param rules 已批准的规则标识列表
	 * @param reason 具体技术理由
	 */
	public record ApprovedExemptEntry(
			String ownerClass,
			String memberSignature,
			List<String> rules,
			String reason) {
	}

	/**
	 * 超出冻结基线（或未登记）的新增违规记录。
	 */
	public record ViolationExcess(ArchViolation violation, int actualCount, int maxAllowedCount) {
	}

	/**
	 * 实测计数低于冻结上限、提示后续收紧的基线条目。
	 */
	public record ShrinkableEntry(BaselineEntry entry, int actualCount) {
	}

	/**
	 * 棘轮比对汇总结果。
	 */
	public record ComparisonResult(List<ViolationExcess> newViolations, List<ShrinkableEntry> shrinkableEntries) {
		/**
		 * 判断当次扫描是否存在新增或超限违规。
		 *
		 * @return true 表示存在新增违规需阻断门禁
		 */
		public boolean hasNewViolations() {
			return !newViolations.isEmpty();
		}
	}
}
