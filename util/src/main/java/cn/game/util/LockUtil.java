package cn.game.util;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.redisson.RedissonMultiLock;
import org.redisson.api.RBucket;
import org.redisson.api.RFuture;
import org.redisson.api.RLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.util.dst.LockSimulationHook;
import cn.game.util.dst.LockSimulationHooks;

/**
 * Redisson分布式锁
 * 尽量避免使用直接获取锁的方法，需要手动释放，增加代码复杂度和出错概率
 * 建议使用封装的自动释放锁的方法 
 * 2020年12月10日 下午4:11:36
 * @author SYQ
 */
public class LockUtil {

	private static final Logger log = LoggerFactory.getLogger(LockUtil.class);
	/** 获取锁时的等待时间 */
	public static final int waitTime = 5;
	/** 锁最长持有时间,到时间后，无论任何情况都会释放锁，防止锁不被释放 */
	public static final int leaseTime = 30;
	
	public static boolean acquire(String key) {
		return acquire(key,leaseTime, TimeUnit.SECONDS); 
	}
	/** 
	 * 获取一个租约，依靠过期时间自动释放
	 * @param key
	 * @param leaseTime
	 * @param unit
	 * @return
	 */
	public static boolean acquire(String key,long leaseTime, TimeUnit unit) {
		LockSimulationHook dst = LockSimulationHooks.current();
		if (dst != null) {
			return dst.acquire(key, leaseTime, unit);
		}
		RBucket<String> leaseBucket = RedisUtil.getRedis().getBucket(key); 	    
		return leaseBucket.trySet("1", leaseTime, unit);
	}
	public static RFuture<Boolean> acquireAsync(String key) {
		return acquireAsync(key,leaseTime, TimeUnit.SECONDS); 
	}
	public static RFuture<Boolean> acquireAsync(String key, long leaseTime, TimeUnit unit) {
		LockSimulationHook dst = LockSimulationHooks.current();
		if (dst != null) {
			return dst.acquireAsync(key, leaseTime, unit);
		}
		RBucket<String> leaseBucket = RedisUtil.getRedis().getBucket(key); 	    
		return leaseBucket.trySetAsync("1", leaseTime, unit);
	}
	
	/**
	 * 同步获取锁，如果正常获取到锁则直接锁定,处理完业务后需要手动释放锁
	 * @param locks
	 * @return lock，成功获取到锁，只能在获取锁成功情况下才能进行后续处理； null，获取锁失败
	 * 
	 */
	public static RLock tryLockSync(String... locks) {
		LockSimulationHook dst = LockSimulationHooks.current();
		if (dst != null) {
			return dst.tryLockSync(waitTime, leaseTime, TimeUnit.SECONDS, locks);
		}
		RLock lock = initLock(locks);
		try {
			boolean tryLock = lock.tryLock(waitTime, leaseTime, TimeUnit.SECONDS);
			if (tryLock) {
				return lock;
			}
		} catch (Exception e) {
			log.warn("try lock failed [{}]", Arrays.toString(locks));
		}
		log.warn("Thread[{}] lock failed, locks[{}] : ", Thread.currentThread().getName(), locks);
		return null;
	}

	/**
	 * 同步获取锁，如果正常获取到锁则直接锁定,处理完业务后需要手动释放锁
	 * @param waitTime
	 * @param leaseTime
	 * @param unit
	 * @param locks
	 * @return lock，成功获取到锁，只能在获取锁成功情况下才能进行后续处理； null，获取锁失败
	 */
	public static RLock tryLockSync(long waitTime, long leaseTime, TimeUnit unit, String... locks) {
		TimeUnit effectiveUnit = unit != null ? unit : TimeUnit.SECONDS;
		LockSimulationHook dst = LockSimulationHooks.current();
		if (dst != null) {
			return dst.tryLockSync(waitTime, leaseTime, effectiveUnit, locks);
		}
		RLock lock = initLock(locks);
		try {
			boolean tryLock = lock.tryLock(waitTime, leaseTime, effectiveUnit);
			if (tryLock) {
				return lock;
			}
		} catch (Exception e) {
			log.warn("try lock failed [{}]", Arrays.toString(locks));
		}
		log.warn("Thread[{}] lock failed, locks[{}] : ", Thread.currentThread().getName(), locks);
		return null;
	}

	/**
	 * 尝试同步获取锁，如果获取不到立刻返回，需要手动释放锁
	 * @param leaseTime 锁过期时间(秒)
	 * @param keys
	 * @return lock lock !=null 则获取到锁，否则 未获取到锁
	 */
	public static RLock tryLockNoWait(int leaseTime, String... keys) {
		LockSimulationHook dst = LockSimulationHooks.current();
		if (dst != null) {
			return dst.tryLockNoWait(leaseTime, keys);
		}
		RLock lock = initLock(keys);
		boolean tryLock = false;
		try {
			tryLock = lock.tryLock(0, leaseTime, TimeUnit.SECONDS);
		} catch (Exception e) {

		}
		if (tryLock){
			return lock;
		}
		return null;
	}

	/** 
	 * 获取一个不过期的锁，如果获取不到立刻返回。{@link #tryLockSync(String...)}
	 * 谨慎使用，一般不能长时间持有锁
	 * @param locks
	 * @return 获取到的锁，没获取到返回null
	 */
	public static RLock tryLockNoExpiredNoWaitSync(String... locks) {
		LockSimulationHook dst = LockSimulationHooks.current();
		if (dst != null) {
			return dst.tryLockNoExpiredNoWaitSync(locks);
		}
		RLock lock = initLock(locks);
		try {
			boolean tryLock = lock.tryLock(0, -1, TimeUnit.SECONDS);
			if (tryLock) {
				return lock;
			}
		} catch (Exception e) {
			log.warn("try lock failed [{}]", Arrays.toString(locks));
		}
		log.warn("Thread[{}] lock failed, locks[{}] : ", Thread.currentThread().getName(), locks);
		return null;
	}
	/**
	 * 异步获取锁，建议使用
	 *              {@link LockUtil#lockAndRunAsync(Consumer, String...)}代替
	 * @param locks
	 * @return
	 */
	public static RFuture<Boolean> lockAsync(String... locks) {
		LockSimulationHook dst = LockSimulationHooks.current();
		if (dst != null) {
			return dst.lockAsync(locks);
		}

		RLock lock = initLock(locks);
		return lock.tryLockAsync(waitTime, leaseTime, TimeUnit.SECONDS);
	}
	/**
	 * 获取锁之后 直接执行任务,不用释放锁,但是执行任务之前，需要判断是否获取到锁
	 * @param action
	 * @param locks
	 */
	public static void lockAndRunAsync(Consumer<? super Boolean> action, String... locks) {
		LockSimulationHook dst = LockSimulationHooks.current();
		if (dst != null) {
			dst.lockAndRunAsync(action, locks);
			return;
		}

		RLock lock = initLock(locks);
		long threadId = Thread.currentThread().threadId();
		RFuture<Boolean> future = lock.tryLockAsync(waitTime, leaseTime, TimeUnit.SECONDS);

		future.onComplete((res, e) -> {
			try {
				if (e != null) {
					log.error("", e);
				}
				action.accept(res == null ? false : res);
			} catch (Exception e1) {
				log.error("", e1);
			} finally {
				if (res != null && res == true) {
					lock.unlockAsync(threadId).onComplete((r, ee) -> {
						if (ee != null) {
							log.warn("unlock error,locks {} ", locks, ee);
						}
					});
				}
			}
		});
	}
	/**
	 * 对key获取锁之后，在处理数据
	 * @param action
	 *            获取数据后的操作
	 * @param failAction
	 *            失败操作
	 * @param keys
	 *            键集合
	 */
	public static void lockAndRunAsync(Consumer<List<?>> action, Consumer<?> failAction, String... keys) {
		LockSimulationHook dst = LockSimulationHooks.current();
		if (dst != null) {
			dst.lockAndRunAsyncBatch(action, failAction, keys);
			return;
		}

		RLock lock = initLock(keys);
		long threadId = Thread.currentThread().threadId();
		RFuture<Boolean> future = lock.tryLockAsync(waitTime, leaseTime, TimeUnit.SECONDS);
		future.onComplete((res, e) -> {
			try {
				if (e != null) {
					log.error("", e);
				}
				if (res == null || res == false) {
					if (failAction != null) {
						failAction.accept(null);
					}
				} else {
					RedisUtil.getAndWaitAsyncBatch(action, keys);
				}
			} catch (Exception e1) {
				log.error("", e1);
			} finally {
				if (res != null && res == true) {
					lock.unlockAsync(threadId).onComplete((r, ee) -> {
						if (ee != null) {
							log.warn("unlock error,locks {} ", Arrays.toString(keys), ee);
						}
					});
				}
			}
		});
	}

	/**
	 * 把key转化为对应的锁字符串
	 * @param key
	 * @return
	 */
	public static String getLockKey(String key) {
		return "LOCK_" + key;
	}
	/**
	 * 把key转化为对应的锁字符串
	 * @param keys
	 * @return
	 */
	public static String[] getLockKey(String... keys) {
		String[] ret = new String[keys.length];
		for (int i = 0; i < keys.length; i++) {
			ret[i] = getLockKey(keys[i]);
		}
		return ret;
	}

	/**
	 * 释放锁，解锁和加锁应该在同一个线程
	 * @param lock
	 */
	public static void unlock(RLock lock) {
		LockSimulationHook dst = LockSimulationHooks.current();
		if (dst != null) {
			dst.unlock(lock);
			return;
		}
		if (lock == null) {
			return ; 
		}
		lock.unlockAsync().onComplete((r, e) -> {
			if (e != null) {
				log.warn("unlock error,lock {} {}", lock, e);
			}
		});
	}

	public static RLock initLock(String... locks) {
		LockSimulationHook dst = LockSimulationHooks.current();
		if (dst != null) {
			return dst.initLock(locks);
		}
		if (locks == null || locks.length == 0) {
			throw new IllegalArgumentException("locks cannot be null or empty");
		}
		locks = getLockKey(locks);
		RLock lock;
		if (locks.length == 1) {
			lock = RedisUtil.getRedis().getLock(locks[0]);
		} else {
			RLock[] lockArray = new RLock[locks.length];
			Arrays.sort(locks);
			for (int i = 0; i < locks.length; i++) {
				lockArray[i] = RedisUtil.getRedis().getLock(locks[i]);
			}
			lock = new RedissonMultiLock(lockArray);
		}
		return lock;
	}
	public static void main(String[] args) throws Exception {

		
		RedisUtil.set("a", "a");
		RedisUtil.set("b", "b");
		RedisUtil.set("c", "c");
		RedisUtil.set("d", "d");
		// 同步
		RLock myLock = null;
		try {
		    myLock = LockUtil.tryLockNoExpiredNoWaitSync("someOtherKey"); 
		    
		    if (myLock != null) {
		        // ... 只有在获取锁成功时才执行 ...
		    } else {
		        // ... 获取锁失败的逻辑 ...
		    }
		    
		} catch (Exception e) {
		    log.error("业务异常", e);
		} finally {
			// 必须解锁
		    LockUtil.unlock(myLock);
		}
		Consumer<?> failConsumer = r -> {
			System.err.println("获取锁失败");
		};
		new Thread(() -> {
			// 异步
			lockAndRunAsync(r -> {
				for (Object object : r) {
					System.out.println("第二次消费数据： " + object);
				}
			}, failConsumer, "a", "b");
		}).start();
		// 异步
		lockAndRunAsync(r -> {
			for (Object object : r) {
				System.out.println("消费数据： " + object);
			}
		}, failConsumer, "a", "b");
	
	}
}
