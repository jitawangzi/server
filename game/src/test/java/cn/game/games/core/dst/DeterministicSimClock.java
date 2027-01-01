package cn.game.games.core.dst;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Objects;

/**
 * 确定性仿真虚拟时钟。
 * 完全脱离物理墙钟滴答，并显式固定不可变业务时区（默认 {@code Asia/Shanghai}），
 * 保证同一 64 位种子在 UTC CI 与 UTC+8 开发机跨时区运行时均产生比特级一致的时间戳序列与跨天边界。
 */
public final class DeterministicSimClock {

	/** 默认固定业务时区（消除跨时区 CI 与开发机日界/05:00 业务日漂移） */
	public static final ZoneId DEFAULT_ZONE_ID = ZoneId.of("Asia/Shanghai");

	/** 固定虚拟时区 */
	private final ZoneId zoneId;
	/** 当前虚拟毫秒时间戳 */
	private long currentMillis;
	/** 时钟前进前钩子（仅由 DeterministicScheduler.awaitWithException 短期注册，用于捕获回调跳时钟前的真实完成时间） */
	private final java.util.List<Runnable> beforeAdvanceListeners = new java.util.ArrayList<>();

	synchronized void addBeforeAdvanceListener(Runnable listener) {
		if (listener != null) {
			beforeAdvanceListeners.add(listener);
		}
	}

	synchronized void removeBeforeAdvanceListener(Runnable listener) {
		if (listener != null) {
			beforeAdvanceListeners.remove(listener);
		}
	}

	private void notifyBeforeAdvance(long nextMillis) {
		if (nextMillis <= currentMillis || beforeAdvanceListeners.isEmpty()) {
			return;
		}
		for (Runnable listener : new java.util.ArrayList<>(beforeAdvanceListeners)) {
			listener.run();
		}
	}

	/**
	 * 以指定初始毫秒时间戳与默认固定时区构造虚拟时钟。
	 *
	 * @param initialMillis 初始虚拟时间（毫秒）
	 */
	public DeterministicSimClock(long initialMillis) {
		this(initialMillis, DEFAULT_ZONE_ID);
	}

	/**
	 * 以指定初始毫秒时间戳与不可变固定时区构造虚拟时钟。
	 *
	 * @param initialMillis 初始虚拟时间（毫秒）
	 * @param zoneId 不可变虚拟时区
	 */
	public DeterministicSimClock(long initialMillis, ZoneId zoneId) {
		this.currentMillis = initialMillis;
		this.zoneId = Objects.requireNonNull(zoneId, "zoneId must not be null");
	}

	/**
	 * 返回当前虚拟时钟绑定的不可变时区。
	 *
	 * @return 固定虚拟时区
	 */
	public ZoneId zoneId() {
		return zoneId;
	}

	/**
	 * 读取当前虚拟毫秒时间戳。
	 *
	 * @return 当前虚拟时间（毫秒）
	 */
	public synchronized long nowMillis() {
		return currentMillis;
	}

	/**
	 * 将虚拟时钟向前推进指定毫秒数。
	 *
	 * @param deltaMillis 增量毫秒数（必须 {@code >= 0}）
	 * @return 推进后的虚拟毫秒时间戳
	 */
	public synchronized long advanceBy(long deltaMillis) {
		if (deltaMillis < 0L) {
			throw new IllegalArgumentException("deltaMillis must be >= 0, actual=" + deltaMillis);
		}
		long next = DeterministicScheduler.saturatedAdd(currentMillis, deltaMillis);
		notifyBeforeAdvance(next);
		currentMillis = next;
		return currentMillis;
	}

	/**
	 * 将虚拟时钟推进至目标毫秒时间戳（严禁倒拨）。
	 *
	 * @param targetMillis 目标虚拟毫秒时间戳
	 * @return 推进后的虚拟毫秒时间戳
	 */
	public synchronized long advanceTo(long targetMillis) {
		if (targetMillis < currentMillis) {
			throw new IllegalArgumentException("Cannot rewind virtual clock: current=" + currentMillis + ", target=" + targetMillis);
		}
		notifyBeforeAdvance(targetMillis);
		currentMillis = targetMillis;
		return currentMillis;
	}

	/**
	 * 只读预览下一个自然日 {@code 00:00:01} 边界的目标虚拟时间戳（不修改当前时钟）。
	 *
	 * @return 目标虚拟毫秒时间戳
	 */
	public synchronized long peekNextMidnightMillis() {
		LocalDate currentDate = Instant.ofEpochMilli(currentMillis).atZone(zoneId).toLocalDate();
		LocalDateTime nextMidnight = currentDate.plusDays(1).atTime(0, 0, 1);
		long target = nextMidnight.atZone(zoneId).toInstant().toEpochMilli();
		return Math.max(DeterministicScheduler.saturatedAdd(currentMillis, 1L), target);
	}

	/**
	 * 将虚拟时钟瞬移至下一个自然日 {@code 00:00:01} 边界之后。
	 *
	 * @return 跳转后的虚拟毫秒时间戳
	 */
	public synchronized long advanceAcrossNextMidnight() {
		long next = peekNextMidnightMillis();
		notifyBeforeAdvance(next);
		currentMillis = next;
		return currentMillis;
	}

	/**
	 * 只读预览下一个 {@code 05:00:01} 业务日边界的目标虚拟时间戳（不修改当前时钟）。
	 *
	 * @return 目标虚拟毫秒时间戳
	 */
	public synchronized long peekNextBusinessDay5Millis() {
		LocalDateTime now = Instant.ofEpochMilli(currentMillis).atZone(zoneId).toLocalDateTime();
		LocalDateTime today5 = now.toLocalDate().atTime(5, 0, 1);
		LocalDateTime nextBusiness = now.isBefore(today5) ? today5 : today5.plusDays(1);
		long target = nextBusiness.atZone(zoneId).toInstant().toEpochMilli();
		return Math.max(DeterministicScheduler.saturatedAdd(currentMillis, 1L), target);
	}

	/**
	 * 将虚拟时钟瞬移至下一个 {@code 05:00:01} 业务日边界之后。
	 *
	 * @return 跳转后的虚拟毫秒时间戳
	 */
	public synchronized long advanceAcrossNextBusinessDay5() {
		long next = peekNextBusinessDay5Millis();
		notifyBeforeAdvance(next);
		currentMillis = next;
		return currentMillis;
	}
}
