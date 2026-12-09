package io.firebus;

import java.util.List;
import java.util.concurrent.CountDownLatch;

import io.firebus.information.Statistics;

//Verifies that the thread pool telemetry reaches the periodic heartbeat: the redback watchdog
//prints firebus.getStatistics() as "rb.watch.firebus", so every pool must appear there with its
//current queue depth, the peak depth since the last report, and its thread ceiling - the
//starvation signal that was invisible during the Dec 8 incident.
public class PoolStatisticsTest
{
	protected static final String NETWORK = "firebustest_poolstats";
	protected static final int MAX_THREADS = 20; // every work pool is created with this ceiling
	protected static final int CLEANUP_MAX_THREADS = 4; // the cleanup pool is small and fixed

	public static void main(String[] args) throws Exception
	{
		Firebus fb = new Firebus(0, NETWORK, "testpassword");
		final CountDownLatch release = new CountDownLatch(1);
		try
		{
			List<Statistics> stats = fb.getStatistics();
			checkHasPool(stats, "pool.Stream");
			checkHasPool(stats, "pool.Service");
			checkHasPool(stats, "pool.Mesg");
			checkHasPool(stats, "pool.adhoc");

			//The cleanup pool (correlation expiry handling) must appear too: it is the pool
			//that keeps stream cleanup possible when the stream pool is exhausted.
			Statistics cleanup = find(stats, "pool.Cleanup");
			check(cleanup != null, "pool.Cleanup missing from the heartbeat statistics: " + stats);
			check(cleanup.limitCount == CLEANUP_MAX_THREADS, "pool.Cleanup should report the thread ceiling (" + CLEANUP_MAX_THREADS + "), got " + cleanup.limitCount);

			//Fill the adhoc pool with more blocking tasks than it has threads: the backlog must
			//show up as queue depth in the next report.
			for(int i = 0; i < 25; i++) {
				fb.runAdhoc(new Runnable() {
					public void run() {
						try { release.await(); } catch(InterruptedException e) { }
					}
				});
			}
			Thread.sleep(1500); // let the pool's threads pick up what they can; the rest queue

			Statistics adhoc = find(fb.getStatistics(), "pool.adhoc");
			check(adhoc != null, "pool.adhoc missing from the second report");
			check(adhoc.lastPeriodCount >= 5, "Expected the queued adhoc backlog to show up as depth, got " + adhoc.lastPeriodCount);
			check(adhoc.maxCount >= adhoc.lastPeriodCount, "Peak depth (" + adhoc.maxCount + ") should be at least the current depth (" + adhoc.lastPeriodCount + ")");
			System.out.println("PoolStatisticsTest OK (pool telemetry present: " + adhoc + ")");
		}
		finally
		{
			release.countDown();
			fb.close();
		}
	}

	protected static void checkHasPool(List<Statistics> stats, String name)
	{
		Statistics s = find(stats, name);
		check(s != null, name + " missing from the heartbeat statistics: " + stats);
		check(s.limitCount == MAX_THREADS, name + " should report the thread ceiling (" + MAX_THREADS + "), got " + s.limitCount);
		check(s.toString().startsWith(name + ":"), name + " should serialize in the heartbeat format, got: " + s);
	}

	protected static Statistics find(List<Statistics> stats, String name)
	{
		for(Statistics s : stats)
			if(s.name.equals(name))
				return s;
		return null;
	}

	protected static void check(boolean condition, String message)
	{
		if(!condition)
			throw new AssertionError(message);
	}
}
