package io.firebus.threads;

import io.firebus.NodeCore;
import io.firebus.data.DataMap;
import io.firebus.logging.Logger;

public class FirebusThread extends Thread
{
	protected NodeCore nodeCore;
	protected ThreadManager threadManager;
	protected int id;
	protected boolean quit;
	protected boolean ready;
	protected long threadStart;
	protected long expiry;
	protected long longExecWarningTime;
	protected String functionName;
	protected long functionExecutionId = -1;
	protected String trackingId;
	protected String user;
	protected DataMap logData;
	protected long lastStart;
	protected long lastCompletion;
	protected int totalExecutionCount;
	protected long cumulExecutionTime;
	protected long maxExecutionTime;
	protected String maxExecutionTrackingId;
	
	
	public FirebusThread(ThreadManager tm, NodeCore c, int i, String namePart, int p)
	{
		threadManager = tm;
		nodeCore = c;
		id = i;
		quit = false;
		ready = false;
		expiry = -1;
		longExecWarningTime = -1;
		lastStart = -1;
		lastCompletion = -1;
		threadStart = System.currentTimeMillis();
		String name = "fb" + namePart + "Thread" + String.format("%1$" + 2 + "s", id).replace(' ', '0');
		setName(name);
		setPriority(p);
		setDaemon(false);
		start();
	}
	
		
	public void run()
	{
		while(!quit)
		{
			try
			{
				FirebusRunnable fbRunnable = threadManager.getNext();
				if(fbRunnable != null)
				{
					long now = System.currentTimeMillis();
					functionName = fbRunnable.functionName;
					functionExecutionId = fbRunnable.functionExecutionId;
					logData = fbRunnable.logData;
					lastStart = now;
					lastCompletion = -1;
					expiry = now + fbRunnable.timeout; // from the start of the run: time waiting in a busy queue must not count against it
					longExecWarningTime = fbRunnable.longExecWarningTime;
					if((now - fbRunnable.created) > 100) logLongWaitWarning(fbRunnable);
					fbRunnable.runnable.run();
				}
			} 
			catch (Exception e)
			{
				Logger.severe("fb.thread.run", e);
			}
			catch(OutOfMemoryError e) 
			{
				Logger.severe("fb.outofmemory", e);
			}
			finally 
			{
				totalExecutionCount++;
				lastCompletion = System.currentTimeMillis();	
				long dur = lastCompletion - lastStart;
				cumulExecutionTime += dur;
				if(dur > maxExecutionTime) {
					maxExecutionTime = dur;
					maxExecutionTrackingId = trackingId;
				}
				if(longExecWarningTime > -1 && dur > longExecWarningTime) {
					Logger.warning("fb.thread.run.longexec", new DataMap("ms", dur));
				}
				lastStart = -1;
				longExecWarningTime = -1;
				functionName = null;
				functionExecutionId = -1;
				trackingId = null;
				user = null;
				logData = null;
			}
		}
	}
	
	public synchronized void checkExpiry() 
	{
		if(lastStart > -1 && System.currentTimeMillis() > expiry) {
			interrupt();
		}
	}

	public String getFunctionName()
	{
		return functionName;
	}
	
	public long getFunctionExecutionId()
	{
		return functionExecutionId;
	}
	
	public DataMap getFunctionLogData() {
		return logData;
	}
	
	public void setTrackingId(String id) 
	{
		trackingId = id;
	}
	
	public String getTrackingId()
	{
		return trackingId;
	}
	
	public void setUser(String u) 
	{
		user = u;
	}
	
	public String getUser()
	{
		return user;
	}
		
	public void close()
	{
		synchronized(this)
		{
			quit = true;
			interrupt();
		}
	}

	public DataMap getStatus()
	{
		long now = System.currentTimeMillis();
		DataMap status = new DataMap();
		status.put("executing", lastStart > -1);
		if(lastStart == -1) {
			status.put("idleSince", System.currentTimeMillis() - lastCompletion);
		} else {
			status.put("executingFunctionName", functionName);
			status.put("executingFunctionId", functionExecutionId);
			if(trackingId != null)
				status.put("executingTrackingId", trackingId);
			status.put("executingSince", now - lastStart);
		}
		status.put("totalExecutionCount", totalExecutionCount);
		status.put("cumulExecutionTime", cumulExecutionTime);
		if(now > threadStart)
			status.put("utilisation", (100 * cumulExecutionTime / (now - threadStart)));
		DataMap max = new DataMap();
		max.put("time", maxExecutionTime);
		max.put("trackingId", maxExecutionTrackingId);
		status.put("max", max);
		return status;
	}
	
	private void logLongWaitWarning(FirebusRunnable fbr) 
	{
		long now = System.currentTimeMillis();
		long waitDur = now - fbr.created;
		int consumers = threadManager.queue.getConsumers();
		int depth = threadManager.queue.getDepth();
		Logger.warning("fb.thread.run.longwait", new DataMap("ms", waitDur, "consumers", consumers, "depth", depth, "created", fbr.created, "pushed", fbr.pushed, "poped", fbr.poped, "now", now));
		
	}
}
