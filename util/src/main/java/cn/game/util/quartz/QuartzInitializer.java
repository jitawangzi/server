package cn.game.util.quartz;

import java.util.Properties;

import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.impl.StdSchedulerFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class QuartzInitializer
{
	private static Logger		log				= LoggerFactory.getLogger(QuartzInitializer.class);

	private Properties configFile;
	private StdSchedulerFactory	factory;
	private boolean				performShutdown	= true;
	private volatile Scheduler	scheduler		= null;
	private int					startDelay		= 0;

	public QuartzInitializer(Properties properties)
	{
		this.configFile = properties;
	}

	public void Initializer()
	{
		try
		{
			if (configFile != null)
			{
				factory = new StdSchedulerFactory(configFile);
			} else
			{
				factory = new StdSchedulerFactory();
			}

			scheduler = factory.getScheduler();

			if (startDelay <= 0)
			{
				// Start now
				scheduler.start();
				log.info("Scheduler has been started...");
			} else
			{
				// Start delayed
//				scheduler.startDelayed(startDelay);
				log.info("Scheduler will start in " + startDelay + " seconds.");
			}
		} catch (SchedulerException e)
		{

			e.printStackTrace();
		}
	}

	public void destroyed()
	{
		if (!performShutdown) { return; }

		try
		{
			if (scheduler != null && !scheduler.isShutdown())
			{
				// 先进入 standby 阻止任何新触发器启动，再有界等待在途任务收尾（最多 5 秒），最后强制关闭防止停服卡死
				scheduler.standby();
				long deadlineNs = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5L);
				while (!scheduler.getCurrentlyExecutingJobs().isEmpty() && System.nanoTime() < deadlineNs)
				{
					try
					{
						Thread.sleep(50L);
					} catch (InterruptedException ie)
					{
						Thread.currentThread().interrupt();
						break;
					}
				}
				java.util.List<org.quartz.JobExecutionContext> remainingJobs = scheduler.getCurrentlyExecutingJobs();
				if (!remainingJobs.isEmpty())
				{
					java.util.List<String> jobKeys = remainingJobs.stream()
							.map(ctx -> ctx.getJobDetail() != null ? String.valueOf(ctx.getJobDetail().getKey()) : "unknown")
							.toList();
					log.warn("Quartz shutdown grace period (5s) expired with {} running job(s): {}",
							remainingJobs.size(), jobKeys);
				}
				scheduler.shutdown(false);
			}
		} catch (Exception e)
		{
			log.error("Quartz Scheduler failed to shutdown cleanly", e);
		}

		log.info("Quartz Scheduler successful shutdown.");
	}
}
