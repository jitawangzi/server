package cn.game.games.core.dst;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * 确定性仿真虚拟时钟。
 * 完全脱离物理墙钟滴答，仅在仿真调度器或测试用例显式推进时单调前移，
 * 保证同一 64 位种子跨多次运行产生比特级一致的时间戳序列。
 */
public final class DeterministicSimClock {

	/** 当前虚拟毫秒时间戳 */
	private long currentMillis;

	/**
	 * 以指定初始毫秒时间戳构造虚拟时钟。
	 *
	 * @param initialMillis 初始虚拟时间（毫秒）
	 */
	public DeterministicSimClock(long initialMillis) {
		this.currentMillis = initialMillis;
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
		currentMillis = DeterministicScheduler.saturatedAdd(currentMillis, deltaMillis);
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
		currentMillis = targetMillis;
		return currentMillis;
	}

	/**
	 * 只读预览下一个自然日 {@code 00:00:01} 边界的目标虚拟时间戳（不修改当前时钟）。
	 *
	 * @return 目标虚拟毫秒时间戳
	 */
	public synchronized long peekNextMidnightMillis() {
		ZoneId zone = ZoneId.systemDefault();
		LocalDate currentDate = Instant.ofEpochMilli(currentMillis).atZone(zone).toLocalDate();
		LocalDateTime nextMidnight = currentDate.plusDays(1).atTime(0, 0, 1);
		long target = nextMidnight.atZone(zone).toInstant().toEpochMilli();
		return Math.max(DeterministicScheduler.saturatedAdd(currentMillis, 1L), target);
	}

	/**
	 * 将虚拟时钟瞬移至下一个自然日 {@code 00:00:01} 边界之后。
	 *
	 * @return 跳转后的虚拟毫秒时间戳
	 */
	public synchronized long advanceAcrossNextMidnight() {
		currentMillis = peekNextMidnightMillis();
		return currentMillis;
	}

	/**
	 * 只读预览下一个 {@code 05:00:01} 业务日边界的目标虚拟时间戳（不修改当前时钟）。
	 *
	 * @return 目标虚拟毫秒时间戳
	 */
	public synchronized long peekNextBusinessDay5Millis() {
		ZoneId zone = ZoneId.systemDefault();
		LocalDateTime now = Instant.ofEpochMilli(currentMillis).atZone(zone).toLocalDateTime();
		LocalDate targetDate = now.getHour() < 5 ? now.toLocalDate() : now.toLocalDate().plusDays(1);
		LocalDateTime nextBusiness = targetDate.atTime(5, 0, 1);
		long target = nextBusiness.atZone(zone).toInstant().toEpochMilli();
		return Math.max(DeterministicScheduler.saturatedAdd(currentMillis, 1L), target);
	}

	/**
	 * 将虚拟时钟瞬移至下一个 {@code 05:00:01} 业务日边界之后。
	 *
	 * @return 跳转后的虚拟毫秒时间戳
	 */
	public synchronized long advanceAcrossNextBusinessDay5() {
		currentMillis = peekNextBusinessDay5Millis();
		return currentMillis;
	}
}
