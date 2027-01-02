package cn.game.games.core.guard.host;

import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.google.protobuf.Descriptors;
import com.google.protobuf.Message;

import io.agentsop.zerobug.core.QualityInvariantError;
import io.agentsop.zerobug.view.ClientViewEquivalenceOracle;

/**
 * 客户端三态视图字段非恒零活性追踪与死投影拦截器。
 * <p>
 * 三态等价预言机（{@code View A == View B == View C}）天然擅长捕获增量漏推与冷读漏存，
 * 但当业务实现同时在增量响应与登录全量包中漏填某字段（双端恒为默认值 {@code 0} 或空集合）时，
 * 等价关系仍会恒等成立。本追踪器在完整协议序列或有状态属性测试期间观测视图样本，
 * 强制每个非豁免视图字段至少出现一次有效非空赋值或发生一次状态值跃迁，彻底封堵“同源死字段假绿”。
 * </p>
 *
 * @param <TView> 客户端视图类型（支持 Java {@link Record} 或 Protobuf {@link Message}）
 * @author shuyongqiang
 */
public final class ViewFieldLivenessTracker<TView> {

	/** 视图字段全程恒为零值或空默认值从未被有效填充的不变量错误码 */
	public static final String CODE_VIEW_FIELD_NEVER_POPULATED = "VIEW_FIELD_NEVER_POPULATED";

	private final Class<TView> viewType;
	private final boolean protobufMode;
	private final RecordComponent[] recordComponents;
	private final List<Descriptors.FieldDescriptor> protoFields;
	private final Message protoDefaultInstance;
	private final Set<String> trackedFieldNames;
	private final Set<String> exemptFieldNames;
	private final Set<String> liveFields = new LinkedHashSet<>();
	private final Map<String, Object> firstObservedValues = new LinkedHashMap<>();
	private int observedSnapshotCount;

	/**
	 * 构造零豁免字段的视图字段活性追踪器（要求全部字段在测试周期内至少被有效填充一次）。
	 *
	 * @param viewType 视图类对象（必须为具体 Java Record 或 Protobuf Message 子类）
	 */
	public ViewFieldLivenessTracker(Class<TView> viewType) {
		this(viewType, Set.of());
	}

	/**
	 * 构造带具名豁免字段集合的视图字段活性追踪器。
	 *
	 * @param viewType 视图类对象（必须为具体 Java Record 或 Protobuf Message 子类）
	 * @param exemptFieldNames 当前测试场景明确不触达的合法豁免字段名集合（拼写不存在时立即抛错防漏检）
	 */
	public ViewFieldLivenessTracker(Class<TView> viewType, Set<String> exemptFieldNames) {
		this.viewType = Objects.requireNonNull(viewType, "viewType 不允许为 null");
		Set<String> discovered = new LinkedHashSet<>();
		if (viewType.isRecord()) {
			this.protobufMode = false;
			this.recordComponents = viewType.getRecordComponents();
			this.protoFields = List.of();
			this.protoDefaultInstance = null;
			if (this.recordComponents == null || this.recordComponents.length == 0) {
				throw new IllegalArgumentException("Record 视图类型必须至少声明一个组件字段: " + viewType.getName());
			}
			for (RecordComponent rc : this.recordComponents) {
				discovered.add(rc.getName());
			}
		} else if (Message.class.isAssignableFrom(viewType)) {
			this.protobufMode = true;
			this.recordComponents = new RecordComponent[0];
			this.protoDefaultInstance = resolveProtobufDefaultInstance(viewType);
			List<Descriptors.FieldDescriptor> activeProtoFields = new java.util.ArrayList<>();
			for (Descriptors.FieldDescriptor fd : this.protoDefaultInstance.getDescriptorForType().getFields()) {
				if (!fd.getOptions().getDeprecated()) {
					activeProtoFields.add(fd);
					discovered.add(fd.getName());
				}
			}
			if (activeProtoFields.isEmpty()) {
				throw new IllegalArgumentException("Protobuf 视图消息不包含任何非废弃字段: " + viewType.getName());
			}
			this.protoFields = List.copyOf(activeProtoFields);
		} else {
			throw new IllegalArgumentException(
					"ViewFieldLivenessTracker 仅支持具体 Java Record 或 Protobuf Message 视图类，实际类型: " + viewType.getName());
		}

		Set<String> normalizedExempt = new LinkedHashSet<>();
		if (exemptFieldNames != null) {
			for (String raw : exemptFieldNames) {
				if (raw == null || raw.isBlank()) {
					throw new IllegalArgumentException("exemptFieldNames 不允许包含 null 或空白字段名");
				}
				String trimmed = raw.trim();
				if (!discovered.contains(trimmed)) {
					throw new IllegalArgumentException(
							"exemptFieldNames 包含视图类型 " + viewType.getSimpleName() + " 中不存在的字段名 '" + trimmed
									+ "'，合法字段集合=" + discovered);
				}
				normalizedExempt.add(trimmed);
			}
		}
		if (normalizedExempt.size() >= discovered.size()) {
			throw new IllegalArgumentException("严禁将视图类型的全部字段均列入豁免集合: " + viewType.getSimpleName());
		}
		this.trackedFieldNames = Collections.unmodifiableSet(discovered);
		this.exemptFieldNames = Collections.unmodifiableSet(normalizedExempt);
	}

	/**
	 * 观测一次客户端视图快照并更新各字段的活性状态。
	 *
	 * @param view 当前时刻捕获的客户端视图实例
	 */
	public void observe(TView view) {
		Objects.requireNonNull(view, "被观测的客户端视图实例不允许为 null");
		observedSnapshotCount++;
		if (protobufMode) {
			observeProtobufMessage((Message) view);
		} else {
			observeRecordView(view);
		}
	}

	/**
	 * 直接观测三态预言机当前持有的模拟客户端折叠视图（View A）。
	 *
	 * @param oracle 已初始化的客户端三态等价预言机
	 */
	public void observeOracle(ClientViewEquivalenceOracle<TView> oracle) {
		Objects.requireNonNull(oracle, "oracle 不允许为 null");
		TView current = oracle.currentViewA();
		if (current != null) {
			observe(current);
		}
	}

	/**
	 * 获取截至目前仍未观测到任何有效非空赋值或值跃迁的非豁免字段集合。
	 *
	 * @return 未激活死字段只读集合
	 */
	public Set<String> getUnpopulatedFields() {
		Set<String> dead = new LinkedHashSet<>();
		for (String field : trackedFieldNames) {
			if (!exemptFieldNames.contains(field) && !liveFields.contains(field)) {
				dead.add(field);
			}
		}
		return Collections.unmodifiableSet(dead);
	}

	/**
	 * 获取已采集的视图快照总数。
	 *
	 * @return 观测样本数
	 */
	public int getObservedSnapshotCount() {
		return observedSnapshotCount;
	}

	/**
	 * 断言全部非豁免视图字段在观测周期内均已被真实填充或发生值变化；
	 * 若存在全程死字段或零观测样本，立即抛出 {@link QualityInvariantError}。
	 *
	 * @param contextLabel 诊断上下文标识（如模块名或套件名）
	 */
	public void assertAllFieldsLive(String contextLabel) {
		String ctx = (contextLabel == null || contextLabel.isBlank()) ? viewType.getSimpleName() : contextLabel.trim();
		if (observedSnapshotCount <= 0) {
			throw new QualityInvariantError(
					CODE_VIEW_FIELD_NEVER_POPULATED,
					0L,
					"context=" + ctx + ", viewType=" + viewType.getSimpleName() + ", reason=未观测任何视图快照样本");
		}
		Set<String> deadFields = getUnpopulatedFields();
		if (!deadFields.isEmpty()) {
			throw new QualityInvariantError(
					CODE_VIEW_FIELD_NEVER_POPULATED,
					0L,
					"context=" + ctx
							+ ", viewType=" + viewType.getSimpleName()
							+ ", observedSnapshots=" + observedSnapshotCount
							+ ", deadFields=" + deadFields);
		}
	}

	private void observeRecordView(TView view) {
		for (RecordComponent rc : recordComponents) {
			String name = rc.getName();
			if (exemptFieldNames.contains(name) || liveFields.contains(name)) {
				continue;
			}
			Object val;
			try {
				Method accessor = rc.getAccessor();
				accessor.setAccessible(true);
				val = accessor.invoke(view);
			} catch (ReflectiveOperationException e) {
				throw new IllegalStateException(
						"读取 Record 视图字段失败 view=" + viewType.getName() + ", field=" + name, e);
			}
			recordFieldObservation(name, val, isValuePopulated(val));
		}
	}

	private void observeProtobufMessage(Message msg) {
		Map<Descriptors.FieldDescriptor, Object> presentFields = msg.getAllFields();
		for (Descriptors.FieldDescriptor fd : protoFields) {
			String name = fd.getName();
			if (exemptFieldNames.contains(name) || liveFields.contains(name)) {
				continue;
			}
			boolean populated;
			Object val;
			if (fd.isMapField()) {
				val = msg.getField(fd);
				Descriptors.FieldDescriptor valueFd = fd.getMessageType().findFieldByName("value");
				populated = false;
				if (val instanceof Collection<?> entries && valueFd != null) {
					for (Object entryObj : entries) {
						if (entryObj instanceof Message entryMsg && isValuePopulated(entryMsg.getField(valueFd))) {
							populated = true;
							break;
						}
					}
				}
			} else if (fd.isRepeated()) {
				val = msg.getField(fd);
				populated = msg.getRepeatedFieldCount(fd) > 0 && isValuePopulated(val);
			} else if (presentFields.containsKey(fd)) {
				val = presentFields.get(fd);
				Object defaultVal = protoDefaultInstance.getField(fd);
				populated = !Objects.deepEquals(val, defaultVal) && isValuePopulated(val);
			} else {
				val = msg.getField(fd);
				Object defaultVal = protoDefaultInstance.getField(fd);
				populated = !Objects.equals(val, defaultVal);
			}
			recordFieldObservation(name, val, populated);
		}
	}

	private void recordFieldObservation(String fieldName, Object value, boolean populated) {
		if (populated) {
			liveFields.add(fieldName);
			return;
		}
		if (!firstObservedValues.containsKey(fieldName)) {
			firstObservedValues.put(fieldName, value);
		}
	}

	private static boolean isValuePopulated(Object val) {
		if (val == null) {
			return false;
		}
		if (val instanceof Boolean b) {
			return b.booleanValue();
		}
		if (val instanceof Character ch) {
			return ch.charValue() != '\0';
		}
		if (val instanceof Byte || val instanceof Short || val instanceof Integer || val instanceof Long) {
			return ((Number) val).longValue() != 0L;
		}
		if (val instanceof Float || val instanceof Double) {
			double d = ((Number) val).doubleValue();
			return !Double.isNaN(d) && d != 0.0d;
		}
		if (val instanceof Number num) {
			return num.doubleValue() != 0.0d;
		}
		if (val instanceof CharSequence cs) {
			return !cs.isEmpty();
		}
		if (val instanceof com.google.protobuf.ByteString bs) {
			return !bs.isEmpty();
		}
		if (val instanceof Collection<?> col) {
			for (Object elem : col) {
				if (isValuePopulated(elem)) {
					return true;
				}
			}
			return false;
		}
		if (val instanceof Map<?, ?> map) {
			for (Object mapVal : map.values()) {
				if (isValuePopulated(mapVal)) {
					return true;
				}
			}
			return false;
		}
		if (val.getClass().isArray()) {
			int len = Array.getLength(val);
			for (int i = 0; i < len; i++) {
				if (isValuePopulated(Array.get(val, i))) {
					return true;
				}
			}
			return false;
		}
		if (val instanceof Message protoMsg) {
			if (protoMsg.getDescriptorForType().getOptions().getMapEntry()) {
				Descriptors.FieldDescriptor valueFd = protoMsg.getDescriptorForType().findFieldByName("value");
				return valueFd != null && isValuePopulated(protoMsg.getField(valueFd));
			}
			for (Map.Entry<Descriptors.FieldDescriptor, Object> entry : protoMsg.getAllFields().entrySet()) {
				if (isValuePopulated(entry.getValue())) {
					return true;
				}
			}
			return false;
		}
		if (val.getClass().isRecord()) {
			for (RecordComponent nested : val.getClass().getRecordComponents()) {
				try {
					Method acc = nested.getAccessor();
					acc.setAccessible(true);
					if (isValuePopulated(acc.invoke(val))) {
						return true;
					}
				} catch (ReflectiveOperationException e) {
					throw new IllegalStateException("读取嵌套 Record 字段失败: " + val.getClass().getName(), e);
				}
			}
			return false;
		}
		if (val instanceof java.util.Optional<?> opt) {
			return opt.isPresent() && isValuePopulated(opt.get());
		}
		if (val instanceof java.util.OptionalInt oi) {
			return oi.isPresent() && oi.getAsInt() != 0;
		}
		if (val instanceof java.util.OptionalLong ol) {
			return ol.isPresent() && ol.getAsLong() != 0L;
		}
		if (val instanceof java.util.OptionalDouble od) {
			return od.isPresent() && !Double.isNaN(od.getAsDouble()) && od.getAsDouble() != 0.0d;
		}
		if (val instanceof java.util.BitSet bs) {
			return !bs.isEmpty();
		}
		if (val instanceof Enum<?> en) {
			return en.ordinal() != 0;
		}
		if (val instanceof Descriptors.EnumValueDescriptor evd) {
			return evd.getNumber() != 0;
		}
		return true;
	}

	private static Message resolveProtobufDefaultInstance(Class<?> protoClass) {
		try {
			Method m = protoClass.getMethod("getDefaultInstance");
			Object inst = m.invoke(null);
			if (inst instanceof Message msg) {
				return msg;
			}
			throw new IllegalArgumentException("getDefaultInstance 未返回 Message 实例: " + protoClass.getName());
		} catch (ReflectiveOperationException e) {
			throw new IllegalArgumentException(
					"具体 Protobuf Message 视图类必须提供静态 getDefaultInstance(): " + protoClass.getName(), e);
		}
	}
}