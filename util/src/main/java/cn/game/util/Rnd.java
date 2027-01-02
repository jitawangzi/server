package cn.game.util;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map.Entry;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

import cn.game.util.ai.annotation.AiExport;
import cn.game.util.dst.DstNonProdGuard;


/**
 * @ClassName: Rnd
 * @Description: 随机数生成帮助类
 * @author luopeihuai luopeihuai@126.com
 * 2010-12-17 下午02:02:48
 */
@AiExport
public final class Rnd {
//	private static final ThreadLocal<Random> threadLocalRandom = ThreadLocal.withInitial(Random::new);

	public enum ControlledRandomMode {
		NONE, SEED, SEQUENCE
	}

	public static class ControlledRandom extends Random {
		private static final long serialVersionUID = 1L;
		private final ControlledRandomMode mode;
		private final Long seed;
		private final Random seedRandom;
		private final ConcurrentLinkedQueue<Integer> intQueue;
		private final ConcurrentLinkedQueue<Double> doubleQueue;
		private final ConcurrentLinkedQueue<Long> longQueue;
		private final Random fallbackRandom;

		public ControlledRandom(long seed) {
			super(0L);
			this.mode = ControlledRandomMode.SEED;
			this.seed = seed;
			this.seedRandom = new Random(seed);
			this.intQueue = new ConcurrentLinkedQueue<>();
			this.doubleQueue = new ConcurrentLinkedQueue<>();
			this.longQueue = new ConcurrentLinkedQueue<>();
			this.fallbackRandom = this.seedRandom;
		}

		public ControlledRandom(List<Integer> intValues, List<Double> doubleValues, Long fallbackSeed) {
			this(intValues, doubleValues, null, fallbackSeed);
		}

		public ControlledRandom(List<Integer> intValues, List<Double> doubleValues, List<Long> longValues, Long fallbackSeed) {
			super(0L);
			this.mode = ControlledRandomMode.SEQUENCE;
			this.seed = null;
			this.seedRandom = null;
			this.intQueue = new ConcurrentLinkedQueue<>();
			if (intValues != null) {
				this.intQueue.addAll(intValues);
			}
			this.doubleQueue = new ConcurrentLinkedQueue<>();
			if (doubleValues != null) {
				this.doubleQueue.addAll(doubleValues);
			}
			this.longQueue = new ConcurrentLinkedQueue<>();
			if (longValues != null) {
				this.longQueue.addAll(longValues);
			}
			this.fallbackRandom = fallbackSeed != null ? new Random(fallbackSeed) : null;
		}

		private Random getFallbackRandom() {
			return fallbackRandom != null ? fallbackRandom : ThreadLocalRandom.current();
		}

		public ControlledRandomMode getMode() {
			return mode;
		}

		public Long getSeed() {
			return seed;
		}

		public boolean hasNextInt() {
			return mode == ControlledRandomMode.SEQUENCE && !intQueue.isEmpty();
		}

		public Integer pollNextInt() {
			return intQueue.poll();
		}

		public boolean hasNextDouble() {
			return mode == ControlledRandomMode.SEQUENCE && !doubleQueue.isEmpty();
		}

		public int getRemainingInts() {
			return mode == ControlledRandomMode.SEQUENCE ? intQueue.size() : 0;
		}

		public int getRemainingDoubles() {
			return mode == ControlledRandomMode.SEQUENCE ? doubleQueue.size() : 0;
		}

		public boolean hasNextLong() {
			return mode == ControlledRandomMode.SEQUENCE && !longQueue.isEmpty();
		}

		public Long pollNextLong() {
			return longQueue.poll();
		}

		public int getRemainingLongs() {
			return mode == ControlledRandomMode.SEQUENCE ? longQueue.size() : 0;
		}

		@Override
		public synchronized void setSeed(long seed) {
			super.setSeed(seed);
			if (seedRandom != null) {
				synchronized (seedRandom) {
					seedRandom.setSeed(seed);
				}
			}
		}

		@Override
		public int nextInt() {
			if (mode == ControlledRandomMode.SEED) {
				synchronized (seedRandom) {
					return seedRandom.nextInt();
				}
			}
			Integer val = intQueue.poll();
			if (val != null) {
				return val;
			}
			return getFallbackRandom().nextInt();
		}

		@Override
		public int nextInt(int bound) {
			if (bound <= 0) {
				throw new IllegalArgumentException("bound must be positive");
			}
			if (mode == ControlledRandomMode.SEED) {
				synchronized (seedRandom) {
					return seedRandom.nextInt(bound);
				}
			}
			Integer val = intQueue.poll();
			if (val != null) {
				return Math.floorMod(val, bound);
			}
			return getFallbackRandom().nextInt(bound);
		}

		@Override
		public double nextDouble() {
			if (mode == ControlledRandomMode.SEED) {
				synchronized (seedRandom) {
					return seedRandom.nextDouble();
				}
			}
			Double d = doubleQueue.poll();
			if (d != null) {
				return d;
			}
			// 严禁跨队列偷吃 intQueue 导致后续 nextInt 序列错位，空队列统一走独立 fallbackRandom
			return getFallbackRandom().nextDouble();
		}

		@Override
		public float nextFloat() {
			return Math.min((float) nextDouble(), Math.nextDown(1.0f));
		}

		@Override
		protected int next(int bits) {
			return nextInt() >>> (32 - bits);
		}

		@Override
		public int nextInt(int origin, int bound) {
			if (origin >= bound) {
				throw new IllegalArgumentException("bound must be greater than origin");
			}
			long span = (long) bound - (long) origin;
			if (span <= Integer.MAX_VALUE) {
				return origin + nextInt((int) span);
			}
			return (int) (origin + Math.floorMod(nextLong(), span));
		}

		@Override
		public long nextLong() {
			if (mode == ControlledRandomMode.SEED) {
				synchronized (seedRandom) {
					return seedRandom.nextLong();
				}
			}
			Long val = longQueue.poll();
			if (val != null) {
				return val.longValue();
			}
			return getFallbackRandom().nextLong();
		}

		@Override
		public long nextLong(long bound) {
			if (bound <= 0L) {
				throw new IllegalArgumentException("bound must be positive");
			}
			return Math.floorMod(nextLong(), bound);
		}

		@Override
		public long nextLong(long origin, long bound) {
			if (origin >= bound) {
				throw new IllegalArgumentException("bound must be greater than origin");
			}
			long span = bound - origin;
			if (span > 0L) {
				return origin + Math.floorMod(nextLong(), span);
			}
			// 跨度超过 Long.MAX_VALUE 时采用标准拒绝采样，避免 (long)(double * ratio) 饱和钳制导致永不返非负值或越界
			int attempts = 0;
			while (true) {
				long r = (++attempts <= 64) ? nextLong() : getFallbackRandom().nextLong();
				if (r >= origin && r < bound) {
					return r;
				}
			}
		}

		@Override
		public double nextDouble(double bound) {
			if (!(bound > 0.0 && bound < Double.POSITIVE_INFINITY)) {
				throw new IllegalArgumentException("bound must be positive and finite");
			}
			double res = nextDouble() * bound;
			return res < bound ? res : Math.nextDown(bound);
		}

		@Override
		public double nextDouble(double origin, double bound) {
			if (!(origin < bound && (bound - origin) < Double.POSITIVE_INFINITY)) {
				throw new IllegalArgumentException("invalid origin/bound range");
			}
			double res = origin + nextDouble() * (bound - origin);
			return res < bound ? res : Math.nextDown(bound);
		}

		@Override
		public void nextBytes(byte[] bytes) {
			if (bytes == null) {
				return;
			}
			for (int i = 0, len = bytes.length; i < len;) {
				for (int rnd = nextInt(), n = Math.min(len - i, Integer.SIZE / Byte.SIZE); n-- > 0; rnd >>= Byte.SIZE) {
					bytes[i++] = (byte) rnd;
				}
			}
		}

		@Override
		public boolean nextBoolean() {
			return nextDouble() >= 0.5;
		}
	}

	private static volatile ControlledRandom customRandom = null;

	/** 单次请求飞行记录每类型最大随机采样槽位数（超限时显式标记 truncated，防静默重放失真） */
	public static final int MAX_TAP_SAMPLES = 64;
	private static final int[] EMPTY_TAP_INTS = new int[0];
	private static final double[] EMPTY_TAP_DOUBLES = new double[0];
	private static final long[] EMPTY_TAP_LONGS = new long[0];
	private static final ThreadLocal<TapSession> ACTIVE_TAP = new ThreadLocal<>();

	/**
	 * 单次请求随机采样快照（无随机调用时直接复用静态零字节单例 {@link #EMPTY}）。
	 *
	 * @param ints 按调用序记录的整型随机结果序列
	 * @param doubles 按调用序记录的浮点随机结果序列
	 * @param longs 按调用序记录的 64 位长整型随机结果序列
	 * @param truncated 本次请求任一随机队列是否因超出 {@link #MAX_TAP_SAMPLES} 发生截断
	 */
	public record TapSnapshot(int[] ints, double[] doubles, long[] longs, boolean truncated) {
		/** 零随机调用共享空快照，避免绝大多数非随机协议产生堆分配 */
		public static final TapSnapshot EMPTY = new TapSnapshot(EMPTY_TAP_INTS, EMPTY_TAP_DOUBLES, EMPTY_TAP_LONGS, false);

		public boolean isEmpty() {
			return (ints == null || ints.length == 0)
					&& (doubles == null || doubles.length == 0)
					&& (longs == null || longs.length == 0)
					&& !truncated;
		}
	}

	/**
	 * 绑定在当前虚拟线程上的单次协议请求随机采样会话（支持嵌套分发栈式恢复）。
	 */
	public static final class TapSession {
		private final TapSession previous;
		private final Thread ownerThread;
		private volatile boolean closed;
		private int[] ints;
		private int intCount;
		private double[] doubles;
		private int doubleCount;
		private long[] longs;
		private int longCount;
		private boolean truncated;
		private TappedRandom wrapper;

		private TapSession(TapSession previous) {
			this.previous = previous;
			this.ownerThread = Thread.currentThread();
		}

		private void recordInt(int value) {
			if (closed || Thread.currentThread() != ownerThread) {
				return;
			}
			if (intCount >= MAX_TAP_SAMPLES) {
				truncated = true;
				return;
			}
			if (ints == null) {
				ints = new int[8];
			} else if (intCount == ints.length) {
				ints = Arrays.copyOf(ints, Math.min(MAX_TAP_SAMPLES, ints.length * 2));
			}
			ints[intCount++] = value;
		}

		private void recordDouble(double value) {
			if (closed || Thread.currentThread() != ownerThread) {
				return;
			}
			if (value < 0.0 || value >= 1.0 || Double.isNaN(value)) {
				return;
			}
			if (doubleCount >= MAX_TAP_SAMPLES) {
				truncated = true;
				return;
			}
			if (doubles == null) {
				doubles = new double[8];
			} else if (doubleCount == doubles.length) {
				doubles = Arrays.copyOf(doubles, Math.min(MAX_TAP_SAMPLES, doubles.length * 2));
			}
			doubles[doubleCount++] = value;
		}

		private void recordLong(long value) {
			if (closed || Thread.currentThread() != ownerThread) {
				return;
			}
			if (longCount >= MAX_TAP_SAMPLES) {
				truncated = true;
				return;
			}
			if (longs == null) {
				longs = new long[4];
			} else if (longCount == longs.length) {
				longs = Arrays.copyOf(longs, Math.min(MAX_TAP_SAMPLES, longs.length * 2));
			}
			longs[longCount++] = value;
		}

		private Random wrap() {
			if (wrapper == null) {
				wrapper = new TappedRandom(this);
			}
			return wrapper;
		}

		private TapSnapshot toSnapshot() {
			if (intCount == 0 && doubleCount == 0 && longCount == 0 && !truncated) {
				return TapSnapshot.EMPTY;
			}
			int[] outInts = intCount == 0 ? EMPTY_TAP_INTS : Arrays.copyOf(ints, intCount);
			double[] outDoubles = doubleCount == 0 ? EMPTY_TAP_DOUBLES : Arrays.copyOf(doubles, doubleCount);
			long[] outLongs = longCount == 0 ? EMPTY_TAP_LONGS : Arrays.copyOf(longs, longCount);
			return new TapSnapshot(outInts, outDoubles, outLongs, truncated);
		}
	}

	private static final class TappedRandom extends Random {
		private static final long serialVersionUID = 1L;
		private final TapSession tap;

		private TappedRandom(TapSession tap) {
			super(0L);
			this.tap = tap;
		}

		private Random currentDelegate() {
			// 动态解析当前线程的 rawRandom()，彻底消除将 Rnd.getRandom() 误传至其他线程时跨线程共享 ThreadLocalRandom 的风险
			return rawRandom();
		}

		@Override
		protected int next(int bits) {
			int v = currentDelegate().nextInt();
			tap.recordInt(v);
			return v >>> (32 - bits);
		}

		@Override
		public int nextInt() {
			int v = currentDelegate().nextInt();
			tap.recordInt(v);
			return v;
		}

		@Override
		public int nextInt(int bound) {
			int v = currentDelegate().nextInt(bound);
			tap.recordInt(v);
			return v;
		}

		@Override
		public int nextInt(int origin, int bound) {
			if (origin >= bound) {
				throw new IllegalArgumentException("bound must be greater than origin");
			}
			long span = (long) bound - (long) origin;
			if (span <= Integer.MAX_VALUE) {
				return origin + nextInt((int) span);
			}
			return (int) (origin + Math.floorMod(nextLong(), span));
		}

		@Override
		public double nextDouble() {
			double d = currentDelegate().nextDouble();
			tap.recordDouble(d);
			return d;
		}

		@Override
		public double nextDouble(double bound) {
			if (!(bound > 0.0 && bound < Double.POSITIVE_INFINITY)) {
				throw new IllegalArgumentException("bound must be positive and finite");
			}
			double res = nextDouble() * bound;
			return res < bound ? res : Math.nextDown(bound);
		}

		@Override
		public double nextDouble(double origin, double bound) {
			if (!(origin < bound && (bound - origin) < Double.POSITIVE_INFINITY)) {
				throw new IllegalArgumentException("invalid origin/bound range");
			}
			double res = origin + nextDouble() * (bound - origin);
			return res < bound ? res : Math.nextDown(bound);
		}

		@Override
		public float nextFloat() {
			return Math.min((float) nextDouble(), Math.nextDown(1.0f));
		}

		@Override
		public boolean nextBoolean() {
			return nextDouble() >= 0.5;
		}

		@Override
		public long nextLong() {
			long v = currentDelegate().nextLong();
			tap.recordLong(v);
			return v;
		}

		@Override
		public long nextLong(long bound) {
			if (bound <= 0L) {
				throw new IllegalArgumentException("bound must be positive");
			}
			return Math.floorMod(nextLong(), bound);
		}

		@Override
		public long nextLong(long origin, long bound) {
			if (origin >= bound) {
				throw new IllegalArgumentException("bound must be greater than origin");
			}
			long span = bound - origin;
			if (span > 0L) {
				return origin + Math.floorMod(nextLong(), span);
			}
			int attempts = 0;
			while (true) {
				long r;
				if (++attempts <= 64) {
					r = nextLong();
				} else {
					r = currentDelegate().nextLong();
					tap.recordLong(r);
				}
				if (r >= origin && r < bound) {
					return r;
				}
			}
		}

		@Override
		public void nextBytes(byte[] bytes) {
			if (bytes == null) {
				return;
			}
			for (int i = 0, len = bytes.length; i < len;) {
				for (int rnd = nextInt(), n = Math.min(len - i, Integer.SIZE / Byte.SIZE); n-- > 0; rnd >>= Byte.SIZE) {
					bytes[i++] = (byte) rnd;
				}
			}
		}
	}

	/**
	 * 开启当前线程的随机结果旁路采样会话（供 {@code PlayerFlightRecorder} 记录线上请求真实随机轨迹）。
	 *
	 * @return 新开启的采样会话句柄
	 */
	public static TapSession beginThreadTap() {
		TapSession current = ACTIVE_TAP.get();
		TapSession next = new TapSession(current);
		ACTIVE_TAP.set(next);
		return next;
	}

	/**
	 * 结束指定的随机结果旁路采样会话并还原外层会话，返回本次请求期间捕获的随机样本。
	 *
	 * @param session 由 {@link #beginThreadTap()} 返回的会话句柄
	 * @return 随机样本快照（无随机调用时返回零分配 {@link TapSnapshot#EMPTY}）
	 */
	public static TapSnapshot endThreadTap(TapSession session) {
		if (session == null || session.closed) {
			return TapSnapshot.EMPTY;
		}
		session.closed = true;
		if (ACTIVE_TAP.get() == session) {
			if (session.previous == null) {
				ACTIVE_TAP.remove();
			} else {
				ACTIVE_TAP.set(session.previous);
			}
		}
		return session.toSnapshot();
	}

	private static Random rawRandom() {
		ControlledRandom r = customRandom;
		return r != null ? r : ThreadLocalRandom.current();
	}

	/**
	 * 获取整型随机回退源：在 SEQUENCE 模式下 intQueue 耗尽时直接走 fallbackRandom，严禁偷吃 doubleQueue 破坏跨流确定性。
	 */
	private static Random intFallbackRandom(ControlledRandom cr) {
		if (cr != null && cr.getMode() == ControlledRandomMode.SEQUENCE) {
			return cr.getFallbackRandom();
		}
		return cr != null ? cr : ThreadLocalRandom.current();
	}

	/**
	 * 获取当前线程使用的随机源实例，受控模式下返回ControlledRandom，默认返回ThreadLocalRandom；
	 * 若当前请求开启了飞行记录旁路采样，则自动包装轻量采样代理。
	 *
	 * @return 当前可用的Random实例
	 */
	public static Random getRandom() {
		TapSession tap = ACTIVE_TAP.get();
		return tap != null ? tap.wrap() : rawRandom();
	}

	/**
	 * 判断当前是否启用了非生产可控随机源
	 *
	 * @return true表示启用了受控随机源，false表示使用默认系统随机源
	 */
	public static boolean isControlledRandomEnabled() {
		return customRandom != null;
	}

	/**
	 * 设置固定种子受控随机源（仅限非生产环境）
	 *
	 * @param seed 确定性随机数种子
	 */
	public static void setControlledRandomSeed(long seed) {
		DstNonProdGuard.requireNonProduction("Rnd#setControlledRandomSeed");
		customRandom = new ControlledRandom(seed);
	}

	/**
	 * 设置预设序列受控随机源（仅限非生产环境）
	 *
	 * @param intValues 预设整数队列，可为null
	 * @param doubleValues 预设浮点队列，取值必须在[0.0, 1.0)之间，可为null
	 * @param fallbackSeed 序列耗尽后的确定性回退种子，为null时回退至ThreadLocalRandom
	 * @throws IllegalArgumentException 当intValues与doubleValues均为空，或doubleValues越界时抛出
	 */
	public static void setControlledRandomSequence(List<Integer> intValues, List<Double> doubleValues, Long fallbackSeed) {
		setControlledRandomSequence(intValues, doubleValues, null, fallbackSeed);
	}

	/**
	 * 设置包含 64 位长整型样本队列在内的预设序列受控随机源（仅限非生产环境）。
	 *
	 * @param intValues 预设整型样本队列，可为 null
	 * @param doubleValues 预设浮点样本队列（取值在 [0.0, 1.0) 之间），可为 null
	 * @param longValues 预设长整型样本队列，可为 null
	 * @param fallbackSeed 序列耗尽后的回退种子，可为 null
	 */
	public static void setControlledRandomSequence(
			List<Integer> intValues,
			List<Double> doubleValues,
			List<Long> longValues,
			Long fallbackSeed) {
		DstNonProdGuard.requireNonProduction("Rnd#setControlledRandomSequence");
		boolean hasInts = intValues != null && !intValues.isEmpty();
		boolean hasDoubles = doubleValues != null && !doubleValues.isEmpty();
		boolean hasLongs = longValues != null && !longValues.isEmpty();
		if (!hasInts && !hasDoubles && !hasLongs) {
			throw new IllegalArgumentException("intValues, doubleValues and longValues cannot all be empty");
		}
		if (doubleValues != null) {
			for (Double d : doubleValues) {
				if (d == null || Double.isNaN(d) || d < 0.0 || d >= 1.0) {
					throw new IllegalArgumentException("double value must be in [0.0, 1.0): " + d);
				}
			}
		}
		customRandom = new ControlledRandom(intValues, doubleValues, longValues, fallbackSeed);
	}

	/**
	 * 重置受控随机源，完全恢复为默认ThreadLocalRandom
	 */
	public static void resetControlledRandom() {
		customRandom = null;
	}

	/**
	 * 获取当前可控随机源的配置状态与序列剩余条目统计
	 *
	 * @return 包含mode、enabled、seed、remainingInts、remainingDoubles的只读Map
	 */
	public static Map<String, Object> getControlledRandomStatus() {
		Map<String, Object> status = new LinkedHashMap<>();
		ControlledRandom r = customRandom;
		if (r == null) {
			status.put("mode", "NONE");
			status.put("enabled", false);
			return status;
		}
		status.put("mode", r.getMode().name());
		status.put("enabled", true);
		if (r.getMode() == ControlledRandomMode.SEED) {
			status.put("seed", r.getSeed());
		} else if (r.getMode() == ControlledRandomMode.SEQUENCE) {
			status.put("remainingInts", r.getRemainingInts());
			status.put("remainingDoubles", r.getRemainingDoubles());
			status.put("remainingLongs", r.getRemainingLongs());
		}
		return status;
	}
//	private static final // redundant Random removed for convergence
	private static final int RANDOM_CONST = 10000;
	/** 按百分比随机 */
	public static final int RANDOM_PERCENTAGE_CONST = 100;

	/** 最大随机次数 */
	public static final int RANDOM_MAX = 500;

	/**
	 * @Title: get 
	 * @Description: 随机生成一个0到1(不包括)的数 
	 * @return double 返回类型 
	 * @throws
	 */
	public static final double get() {
		return getRandom().nextDouble();
	}

	/**
	 * @Title: get
	 * @Description: 得到一个 min <= x <= max的随机数
	 * @param min
	 * @param max
	 * @return int 返回类型 @throws
	 */
	public static final int get(int min, int max) {
		int span = max - min + 1;
		ControlledRandom cr = customRandom;
		if (span > 0 && cr != null && cr.getMode() == ControlledRandomMode.SEQUENCE) {
			Integer val = cr.pollNextInt();
			if (val != null) {
				int result = min + Math.floorMod(val, span);
				TapSession tap = ACTIVE_TAP.get();
				if (tap != null) {
					tap.recordInt(result - min);
				}
				return result;
			}
		}
		int offset = (int) Math.floor(intFallbackRandom(cr).nextDouble() * span);
		TapSession tap = ACTIVE_TAP.get();
		if (tap != null) {
			tap.recordInt(offset);
		}
		return min + offset;
	}

	/**
	 * 得到一个 min <= x <= max的随机奇数
	 * 
	 * @param min
	 * @param max
	 * @return
	 */
	public static final int getOdd(int min, int max) {
		if (max % 2 == 0)
			--max;
		if (min % 2 == 0)
			++min;
		return min + 2 * (int) (getRandom().nextDouble() * ((max - min) / 2 + 1));
	}

	/**
	 * @Title: nextInt
	 * @Description: 得到一个 0 到 n-1的随机数
	 * @param n
	 * @return int 返回类型 @throws
	 */
	public static final int nextInt(int n) {
		ControlledRandom cr = customRandom;
		if (n > 0 && cr != null && cr.getMode() == ControlledRandomMode.SEQUENCE) {
			Integer val = cr.pollNextInt();
			if (val != null) {
				int result = Math.floorMod(val, n);
				TapSession tap = ACTIVE_TAP.get();
				if (tap != null) {
					tap.recordInt(result);
				}
				return result;
			}
		}
		int result = (int) Math.floor(intFallbackRandom(cr).nextDouble() * n);
		TapSession tap = ACTIVE_TAP.get();
		if (tap != null) {
			tap.recordInt(result);
		}
		return result;
	}
	
	/** 
	 * 返回一个 >= min, < max 的随机数
	 * @param min
	 * @param max
	 * @return
	 */
	public static final int nextInt(int min, int max) {
		int span = max - min;
		ControlledRandom cr = customRandom;
		if (span > 0 && cr != null && cr.getMode() == ControlledRandomMode.SEQUENCE) {
			Integer val = cr.pollNextInt();
			if (val != null) {
				int offset = Math.floorMod(val, span);
				TapSession tap = ACTIVE_TAP.get();
				if (tap != null) {
					tap.recordInt(offset);
				}
				return min + offset;
			}
		}
		int offset = (int) Math.floor(intFallbackRandom(cr).nextDouble() * span);
		TapSession tap = ACTIVE_TAP.get();
		if (tap != null) {
			tap.recordInt(offset);
		}
		return min + offset;
	}

	/**
	 * @Title: nextFloat
	 * @Description: 得到一个 (0 -f] 的随机数
	 * @param n
	 * @return float 返回类型 @throws
	 */
	public static final float nextFloat(float f) {
		return (float) (getRandom().nextDouble() * f);
	}

	/**
	 * @Title: nextInt 
	 * @Description: 随机生成一个整形数 
	 * @return int 返回类型 
	 * @throws
	 */
	public static final int nextInt() {
		return getRandom().nextInt();
	}

	public static final long nextLong() {
		return getRandom().nextLong();
	}

	/**
	 * @Title: nextDouble 
	 * @Description: 生成一个双精度值 0.0d（包括）到 1.0d（不包括） 
	 * @return
	 *         double 返回类型 
	 * @throws
	 */
	public static final double nextDouble() {
		return getRandom().nextDouble();
	}

	/**
	 * @Title: nextDouble 
	 * 生成一个双精度值 ,from（包括）到 to（包括）
	 * @return
	 *         double 返回类型 
	 * @throws
	 */
	public static final double nextDouble(double from, double to) {
		return from + getRandom().nextDouble() * (to - from);
	}

	/**
	 * @Title: nextGaussian 
	 * @Description: 生成一个高斯双精度值 
	 * @return double 返回类型 
	 * @throws
	 */
	public static final double nextGaussian() {
		return getRandom().nextGaussian();
	}

	/**
	 * @Title: nextBoolean 
	 * @Description: 生成随机布尔值 
	 * @return boolean 返回类型 
	 * @throws
	 */
	public static final boolean nextBoolean() {
		return getRandom().nextBoolean();
	}

	/**
	 * @Title: nextBytes 
	 * @Description: 初始化数组 
	 * @param array 
	 * @return void
	 * @throws
	 */
	public static final void nextBytes(final byte[] array) {
		getRandom().nextBytes(array);
	}

	/**
	 * 根据奖励库类别随机出来奖励物品
	 */
	public static int randomIndex(int[] weight) {
		int total = 0;
		for (int i : weight) {
			total += i;
		}

		int rand = Rnd.nextInt(total);
		int current = 0;
		for (int i = 0; i < weight.length; i++) {
			current += weight[i];
			if (rand < current) {
				return i;
			}
		}

		return -1;
	}

	/** 
	 * 按照一个集合里面元素的权重随机。 
	 * @param <T>
	 * @param list
	 * @param function
	 * @return
	 */
	public static <T> int randomIndex(List<T> list, Function<T, Integer> function) {
		int total = 0;
		for (T i : list) {
			total += function.apply(i);
		}
		int rand = Rnd.nextInt(total);
		int current = 0;
		for (int i = 0; i < list.size(); i++) {
			current += function.apply(list.get(i));
			if (rand < current) {
				return i;
			}
		}
		return -1;
	}

	/** 
	 * 按照一个集合里面元素的权重随机。 
	 * @param <T>
	 * @param list
	 * @param function
	 * @return
	 */
	public static <T> T randomElement(List<T> list, Function<T, Integer> function) {
		return list.get(randomIndex(list, function));
	}
	
	/**
	 * 根据奖励的类别获取命中索引
	 * @param maxRandomNum
	 * @param weight
	 * @return
	 */
	public static int randomIndex(int maxRandomNum, int[] weight) {
		int rand = Rnd.nextInt(maxRandomNum);
		int current = 0;
		for (int i = 0; i < weight.length; i++) {
			current += weight[i];
			if (rand < current) {
				return i;
			}
		}

		return -1;
	}

	public static int randomIndex(List<Integer> weight) {
		int total = 0;
		for (int i : weight) {
			total += i;
		}
		int rand = Rnd.nextInt(total);
		//System.out.println("---------------------随机到的随机数={}"+rand);
		int current = 0;
		for (int i = 0; i < weight.size(); i++) {
			current += weight.get(i);
			if (rand < current) {
				return i;
			}
		}

		return -1;
	}
	
	public static int randomIndex(float[] weight) {
		float total = 0;
		for (float i : weight) {
			total += i;
		}

		float rand = Rnd.nextFloat(total);
		float current = 0f;
		for (int i = 0; i < weight.length; i++) {
			current += weight[i];
			if (current > rand) {
				return i;
			}
		}

		return -1;
	}


	public static int randomKey(List<Entry<Integer, Integer>> list) {

		int total = 0;
		for (Entry<Integer, Integer> entry : list) {
			total += entry.getValue();
		}
		int rand = Rnd.nextInt(total);
		int current = 0;

		for (Entry<Integer, Integer> entry : list) {
			current += entry.getValue();
			if (rand < current) {
				return entry.getKey();
			}
		}
		return 0;
	}
	/**
	 * 从带权重的对象集合里随机一个下标
	 * @param list
	 * @return
	 */
	public static int randomWeighableIndex(List<? extends Weightable> list) {
		return randomIndex(list, Weightable::weight);
	}
	/**
	 * 从带权重的对象集合里随机一个下标，排除指定索引的元素
	 * @param excludeIndexs
	 *            排除的索引
	 * @param list
	 * @return
	 */
	public static int randomWeighableIndexExcludeIndex(List<? extends Weightable> list, List<Integer> excludeIndexs) {
		return randomIndexExcludeIndex(list, Weightable::weight, excludeIndexs);
	}
	
	/**
	 * 从带权重的对象集合里随机一个下标，排除指定索引的元素
	 * @param excludeIndexs
	 *            排除的索引
	 * @param list
	 * @return
	 */
	public static <T> int randomIndexExcludeIndex(List<T> list, Function<T, Integer> function, List<Integer> excludeIndexs) {
		int total = 0;
		for (int i = 0; i < list.size(); i++) {
			if (excludeIndexs != null && excludeIndexs.contains(i)) {
				continue;
			}
			total += function.apply(list.get(i));
		}

		int rand = Rnd.nextInt(total);
		int current = 0;
		for (int i = 0; i < list.size(); i++) {
			if (excludeIndexs != null && excludeIndexs.contains(i)) {
				continue;
			}
			current += function.apply(list.get(i));
			if (rand < current)
				return i;
		}

		return -1;
	}

	/**
	 * 从多个集合中，按权重随机出来一个元素
	 * 
	 * @param list
	 * @return
	 */
	@SafeVarargs
	public static <T extends Weightable> T randomWeighableElementFromMultipleList(List<T>... list) {
		int total = 0;
		for (int i = 0; i < list.length; i++) {
			List<T> list2 = list[i];
			for (int j = 0; j < list2.size(); j++) {
				total += list2.get(j).weight();
			}
		}
		int rand = Rnd.nextInt(total);
		int current = 0;

		for (int i = 0; i < list.length; i++) {
			List<T> list2 = list[i];
			for (int j = 0; j < list2.size(); j++) {
				current += list2.get(j).weight();
				if (rand < current)
					return list2.get(j);
			}
		}
		return null;
	}

	/** 
	 * 按照权重随机出来一个元素
	 * @param <T>
	 * @param list
	 * @return
	 */
	public static <T extends Weightable> T randomWeighableElement(List<T> list) {
		return list.get(randomWeighableIndex(list));
	}
	/**
	 * 按权重随机出指定数量的不重复的元素索引
	 * 
	 * @param list
	 * @param count
	 * @return
	 */
	public static List<Integer> randomWeighableIndexsNonRepeating(List<? extends Weightable> list, int count) {

		List<Integer> ret = new ArrayList<Integer>();

		for (int i = 0; i < count; i++) {

			int index = randomWeighableIndexExcludeIndex(list, ret);
			if (index != -1) {
				ret.add(index);
			}
		}
		return ret;
	}

	public static <T> List<Integer> randomIndexsNonRepeating(List<T> list, Function<T, Integer> function, int count) {

		List<Integer> ret = new ArrayList<Integer>();

		for (int i = 0; i < count; i++) {

			int index = randomIndexExcludeIndex(list, function, ret);
			if (index != -1) {
				ret.add(index);
			}
		}
		return ret;
	}
	public static int[] getRandomNumbers(int[] array, int count) {
		if (count > array.length) {
			throw new IllegalArgumentException("Count cannot be greater than the array length.");
		}

		// redundant Random removed for convergence

		// Fisher-Yates 洗牌算法
		for (int i = array.length - 1; i > 0; i--) {
			int j = getRandom().nextInt(i + 1);
			// 交换 array[i] 和 array[j]
			int temp = array[i];
			array[i] = array[j];
			array[j] = temp;
		}

		// 取出前 count 个元素
		int[] result = new int[count];
		System.arraycopy(array, 0, result, 0, count);

		return result;
	}
	/**
	 * 按权重随机出指定数量的不重复的元素索引
	 * 
	 * @param list
	 * @param count
	 * @return
	 */
	public static <T extends Weightable> List<T> randomWeighableElementsNonRepeating(List<T> list, int count) {
		List<T> ret = new ArrayList<>();
		List<Integer> indexs = randomWeighableIndexsNonRepeating(list, count);
		for (int i = 0; i < indexs.size(); i++) {
			T weightable = list.get(indexs.get(i));
			ret.add(weightable);
		}
		return ret;
	}

	/**
	 * 按权重随机出指定数量的不重复的元素
	 * 
	 * @param list
	 * @param count
	 * @return
	 */
	public static <T> List<T> randomElementsNonRepeating(List<T> list, Function<T, Integer> function, int count) {
		List<T> ret = new ArrayList<>();
		List<Integer> indexs = randomIndexsNonRepeating(list, function, count);
		for (int i = 0; i < indexs.size(); i++) {
			T weightable = list.get(indexs.get(i));
			ret.add(weightable);
		}
		return ret;
	}
	
	/**
	 * 索引在start和end之间，按权重随机出来一个
	 * @param weight
	 * @param start
	 * @param end
	 *            可能超过数组最大长度，则从0继续开始
	 * @return
	 */
	public static int random(int[] weight, int start, int end) {

		int ret = 0;
		int max = 0;
		for (int i = start; i < end; i++) {
			if (i > weight.length - 1) {
				max += weight[i - weight.length];
			} else {
				max += weight[i];
			}
		}
		int rand = nextInt(max);
		int current = 0;
		for (; start < end; start++) {
			if (start > weight.length - 1) {
				current += weight[start - weight.length];
			} else {
				current += weight[start];
			}
			if (rand < current) {
				ret = start;
				break;
			}
		}
		return ret > weight.length - 1 ? ret - weight.length : ret;
	}

	/**
	 * 索引在start和end之间，按权重随机出来一个
	 * @param weight
	 * @param start
	 * @param end
	 *            可能超过数组最大长度，则从0继续开始
	 * @return
	 */
	public static int random(List<Integer> weight, int start, int end) {
		int ret = 0;
		int max = 0;
		for (int i = start; i < end; i++) {
			if (i > weight.size() - 1) {
				max += weight.get(i - weight.size());
			} else {
				max += weight.get(i);
			}
		}
		int rand = nextInt(max);
		int current = 0;
		for (; start < end; start++) {
			if (start > weight.size() - 1) {
				current += weight.get(start - weight.size());
			} else {
				current += weight.get(start);
			}
			if (rand < current) {
				ret = start;
				break;
			}
		}
		return ret > weight.size() - 1 ? ret - weight.size() : ret;
	}

	/** 
	 * 从一个指定集合中，随机出指定数量的元素
	 * @param list
	 * @param count
	 * @return
	 */
	public static <E> List<E> randomSubList(List<E> list, int count) {
		if (count <= 0) {
			return Collections.emptyList();
		}
		list = new ArrayList<>(list);
		if (list.size() <= count) {
			return list ; 
		}
		Collections.shuffle(list, getRandom());
		return list.subList(0, count);

	}
	
	/** 
	 * 从一个数组中，随机出指定数量的元素
	 * @param list
	 * @param count
	 * @return
	 */
	public static List<Integer> randomSubList(int[] array, int count) {
		List<Integer> res = new ArrayList<>();
		for (int i : array) {
			res.add(i);
		}
		return randomSubList(res, count);
	}

	/** 
	 * 从一个数组中，随机出指定数量的元素
	 * @param array
	 * @param count
	 * @return
	 */
	public static int[] randomSubArray(int[] array, int count) {
		if (count >= array.length) {
			return array;
		}
		int[] ret = new int[count];
		for (int i = 0; i < ret.length; i++) {
			ret[i] = -1;
		}
		int a = 0;
		for (int i = 0; i < RANDOM_MAX; i++) {
			int index = nextInt(array.length);
			boolean has = false;
			for (int j = 0; j < ret.length; j++) {
				if (ret[j] == array[index]) {
					has = true;
					break;
				}
			}
			if (!has) {
				ret[a++] = array[index];
				if (a == count) {
					break;
				}
			}
		}
		return ret;
	}

	/** 
	 * 一个权重集合，如果当前命中，则继续计算下一个，每命中一个 返回值 + 1
	 * @param weights
	 * @return
	 */
	public static int randomCount(float[] weights) {
		int count = 0;
		for (int i = 0; i < weights.length; i++) {
			if (Rnd.hit(weights[i])) {
				count++;
			} else {
				break;
			}
		}
		return count;
	}
	/** 
	 * 万分比随机
	 * @param value
	 * @return
	 */
	public static boolean hit(int value)
	{
		return Rnd.nextInt(RANDOM_CONST) < value;
	}
	public static boolean hit(float value) {
		return nextDouble() < value;
	}
	/**
	 * 按百分比随机
	 * @param value
	 * @return
	 */
	public static boolean hitPercentage(int value) {
		return Rnd.nextInt(RANDOM_PERCENTAGE_CONST) < value;
	}
	
	/**
	 * 包含两个数字的的数组，0为最小数，1为最大数，在范围中随机
	 * 也允许数组中只有一个元素
	 * @param value
	 * @return
	 */
	public static int randomInRange(int[] value) {
		if (value.length == 0 || value.length > 2) {
			throw new IllegalArgumentException("范围随机数据配置错误： " + Arrays.toString(value));
		}
		if (value.length == 1 || value[0]==value[1]) {
			return value[0] ; 
		}
		return get(value[0], value[1]) ; 
	}

	public static <T> T randomElement(List<T> list) {
		if (list == null || list.isEmpty()) {
			return null;
		}
		return list.get(Rnd.nextInt(list.size())) ; 
	}
	public static <T> T randomElement(T[] array) {
		if (array == null || array.length == 0) {
			return null;
		}
		return array[Rnd.nextInt(array.length)];
	}
	public static int randomInt(int[] array) {
		if (array == null || array.length == 0) {
			throw new IllegalArgumentException("Array cannot be null or empty for random selection.");
		}
		return array[Rnd.nextInt(array.length)];
	}

	public static <T> T randomElement(Collection<T> collection) {
	    T result = null;
	    int count = 0;
	    
	    for (T element : collection) {
	        count++;
	        // 以 1/count 的概率替换当前结果
	        if (nextInt(count) == 0) {
	            result = element;
	        }
	    }
	    return result;
	}
	public static <T> List<T> randomElements(Collection<T> collection, int k) {
	    List<T> reservoir = new ArrayList<>(k);
	    int count = 0;
	    
	    for (T element : collection) {
	        count++;
	        if (count <= k) {
	            // 前k个元素直接加入
	            reservoir.add(element);
	        } else {
	            // 第i个元素以 k/i 的概率替换水塘中的某个元素
	            int randomIndex = nextInt(count);
	            if (randomIndex < k) {
	                reservoir.set(randomIndex, element);
	            }
	        }
	    }
	    
	    return reservoir;
	}
	

	/** 
	 * 从一个Set中随机出一个元素，并且这个元素不在排除的集合中
	 * @param sourceSet
	 * @param excluded
	 * @return
	 */
	public static <T> T randomElementExcluded(Set<T> sourceSet, Collection<T> excluded) {
		if (sourceSet == null || sourceSet.isEmpty()) {
			return null;
		}
		Set<T> validElements = new HashSet<>(sourceSet);
		validElements.removeAll(excluded);

		if (validElements.isEmpty()) {
			return null;
		}
		int randomIndex = nextInt(validElements.size());
		int i = 0;
		for (T element : validElements) {
			if (i == randomIndex) {
				return element;
			}
			i++;
		}
		return null;
	}

	/** 
	 * id;weight|id;weight
	 * 按weight随机出来id
	 * @param array
	 * @return
	 */
	public static int randomId(int[][] array) {
		if (array.length == 1 && array[0].length == 1) {
			return array[0][0];
		}
		int total = 0;
		for (int i = 0; i < array.length; i++) {
			total += array[i][1];
		}
		int rand = Rnd.nextInt(total);
		int current = 0;

		for (int i = 0; i < array.length; i++) {
			current += array[i][1];
			if (rand < current)
				return array[i][0];
		}
		return -1;
	}
	/**
	 * 生成指定范围内的N个不重复随机数
	 *
	 * @param start 起始值（包含）
	 * @param end 结束值（包含）
	 * @param n 需要生成的随机数个数
	 * @return 包含N个不重复随机数的列表
	 * @throws IllegalArgumentException 当参数不合法时抛出异常
	 */
	public static List<Integer> generateRandomNumbers(int start, int end, int n) {
		// 参数验证
		if (start > end) {
			throw new IllegalArgumentException("起始值不能大于结束值");
		}
		int rangeSize = end - start + 1;
		if (n > rangeSize) {
			throw new IllegalArgumentException("请求的随机数个数不能超过范围大小");
		}
		if (n <= 0) {
			return new ArrayList<>();
		}
		// 创建完整范围列表并随机打乱
		List<Integer> allNumbers = new ArrayList<>(rangeSize);
		for (int i = start; i <= end; i++) {
			allNumbers.add(i);
		}
		Collections.shuffle(allNumbers, getRandom());
		return allNumbers.subList(0, n);
	}
	
	public static void main(String args[]) {
		int[] x = new int[] {11,22,33,44,55,66} ; 
		int[] randomSubArray = randomSubArray(x, 3);
		for (int i : randomSubArray) {
			System.out.println(i);
		}
	}
}
