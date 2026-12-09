package cn.game.games.net.game.gm.repair.patch;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import cn.game.util.DateUtil;

/**
 * 热补丁整包原子生命周期句柄（1 JAR = 1 PatchBundle），共享同一个隔离 URLClassLoader 与在途引用计数。
 *
 * @author shuyongqiang
 */
public final class HotRepairPatchBundle {

	public static final String SOURCE_LOCAL_DIR = "LOCAL_DIR";
	public static final String SOURCE_COMPILE = "SOURCE_COMPILE";
	public static final String SOURCE_UPLOAD_JAR = "UPLOAD_JAR";

	private final String patchId;
	private final String jarFileName;
	private final String sha256;
	private final Path stagingJar;
	private final String sourceType;
	private final Map<String, PatchOperatorEntry> operators;
	private final List<String> repairIds;
	private final Map<String, String> customPanels;
	private final List<String> panelIds;
	private final long loadedAtMs;
	private final String loadedAt;
	private final String loadedBy;

	private volatile HotRepairPatchClassLoader classLoader;
	private volatile long unloadedAtMs;
	private volatile String unloadedBy;

	final AtomicReference<HotRepairPatchState> state = new AtomicReference<>(HotRepairPatchState.ACTIVE);
	final AtomicInteger inFlight = new AtomicInteger(0);
	final AtomicBoolean closeScheduled = new AtomicBoolean(false);

	public HotRepairPatchBundle(
			String patchId,
			String jarFileName,
			String sha256,
			Path stagingJar,
			HotRepairPatchClassLoader classLoader,
			Map<String, PatchOperatorEntry> operators,
			String loadedBy) {
		this(patchId, jarFileName, sha256, stagingJar, SOURCE_LOCAL_DIR, classLoader, operators, Collections.emptyMap(), loadedBy);
	}

	public HotRepairPatchBundle(
			String patchId,
			String jarFileName,
			String sha256,
			Path stagingJar,
			String sourceType,
			HotRepairPatchClassLoader classLoader,
			Map<String, PatchOperatorEntry> operators,
			Map<String, String> customPanels,
			String loadedBy) {
		this.patchId = patchId;
		this.jarFileName = jarFileName;
		this.sha256 = sha256;
		this.stagingJar = stagingJar;
		this.sourceType = (sourceType != null && !sourceType.isBlank()) ? sourceType.trim() : SOURCE_LOCAL_DIR;
		this.classLoader = classLoader;
		this.operators = Collections.unmodifiableMap(new LinkedHashMap<>(operators));
		this.repairIds = Collections.unmodifiableList(new ArrayList<>(this.operators.keySet()));
		Map<String, String> safePanels = (customPanels != null && !customPanels.isEmpty())
				? Collections.unmodifiableMap(new LinkedHashMap<>(customPanels))
				: Collections.emptyMap();
		this.customPanels = safePanels;
		this.panelIds = Collections.unmodifiableList(new ArrayList<>(safePanels.keySet()));
		this.loadedAtMs = DateUtil.currentTimeMillis();
		this.loadedAt = DateUtil.nowDateTime().format(DateUtil.formatter);
		this.loadedBy = (loadedBy != null && !loadedBy.isBlank()) ? loadedBy.trim() : "system";
	}

	public String getSourceType() {
		return sourceType;
	}

	public List<String> getPanelIds() {
		return panelIds;
	}

	public String getCustomPanelHtml(String panelId) {
		if (panelId == null || panelId.isBlank()) {
			return null;
		}
		return customPanels.get(panelId.trim());
	}

	public String getPatchId() {
		return patchId;
	}

	public String getJarFileName() {
		return jarFileName;
	}

	public String getSha256() {
		return sha256;
	}

	public Path getStagingJar() {
		return stagingJar;
	}

	public HotRepairPatchClassLoader getClassLoader() {
		return classLoader;
	}

	public Map<String, PatchOperatorEntry> getOperators() {
		return operators;
	}

	public PatchOperatorEntry getOperator(String repairId) {
		return operators.get(repairId);
	}

	public List<String> getRepairIds() {
		return repairIds;
	}

	public long getLoadedAtMs() {
		return loadedAtMs;
	}

	public String getLoadedAt() {
		return loadedAt;
	}

	public String getLoadedBy() {
		return loadedBy;
	}

	public HotRepairPatchState getState() {
		return state.get();
	}

	public int getInFlightCount() {
		return inFlight.get();
	}

	public long getUnloadedAtMs() {
		return unloadedAtMs;
	}

	public String getUnloadedBy() {
		return unloadedBy;
	}

	void markUnloadedBy(String operator) {
		this.unloadedBy = (operator != null && !operator.isBlank()) ? operator.trim() : "system";
	}

	void markUnloadedCompleted() {
		this.unloadedAtMs = DateUtil.currentTimeMillis();
		this.state.set(HotRepairPatchState.UNLOADED);
	}

	/**
	 * 卸载关流后清空全部对补丁类实例与隔离 ClassLoader 的强引用，确保 Metaspace 可被 GC 回收
	 */
	void clearReferences() {
		for (PatchOperatorEntry entry : operators.values()) {
			entry.clearInstance();
		}
		this.classLoader = null;
	}

	/**
	 * 单个补丁算子静态元数据与实例引用封装（缓存纯宿主基础类型，卸载时断开实例引用）
	 */
	public static final class PatchOperatorEntry {
		private final String repairId;
		private final String description;
		private final List<String> requiredParams;
		private final List<String> optionalParams;
		private final List<String> affectedModules;
		private final Map<String, Object> uiSchema;
		private volatile HotRepairPatch instance;

		public PatchOperatorEntry(
				String repairId,
				String description,
				List<String> requiredParams,
				List<String> optionalParams,
				List<String> affectedModules,
				HotRepairPatch instance) {
			this(repairId, description, requiredParams, optionalParams, affectedModules, Collections.emptyMap(), instance);
		}

		public PatchOperatorEntry(
				String repairId,
				String description,
				List<String> requiredParams,
				List<String> optionalParams,
				List<String> affectedModules,
				Map<String, Object> uiSchema,
				HotRepairPatch instance) {
			this.repairId = repairId;
			this.description = description != null ? description : "";
			this.requiredParams = Collections.unmodifiableList(requiredParams != null ? new ArrayList<>(requiredParams) : Collections.emptyList());
			this.optionalParams = Collections.unmodifiableList(optionalParams != null ? new ArrayList<>(optionalParams) : Collections.emptyList());
			this.affectedModules = Collections.unmodifiableList(affectedModules != null ? new ArrayList<>(affectedModules) : Collections.emptyList());
			this.uiSchema = uiSchema != null ? uiSchema : Collections.emptyMap();
			this.instance = instance;
		}

		public String getRepairId() {
			return repairId;
		}

		public String getDescription() {
			return description;
		}

		public List<String> getRequiredParams() {
			return requiredParams;
		}

		public List<String> getOptionalParams() {
			return optionalParams;
		}

		public List<String> getAffectedModules() {
			return affectedModules;
		}

		public Map<String, Object> getUiSchema() {
			return uiSchema;
		}

		public HotRepairPatch getInstance() {
			return instance;
		}

		void clearInstance() {
			this.instance = null;
		}
	}
}
