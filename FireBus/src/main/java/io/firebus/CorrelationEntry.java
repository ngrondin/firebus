package io.firebus;

import java.util.HashMap;
import java.util.Map;

import io.firebus.interfaces.CorrelationListener;
import io.firebus.logging.Level;
import io.firebus.logging.Logger;
import io.firebus.threads.ThreadManager;
import io.firebus.data.DataMap;

public class CorrelationEntry {
	protected int id;
	protected int sequence;
	protected Message firstOutboundMessage;
	protected Message lastReceivedInboundMessage;
	protected Message lastPoppedInboundMessage;
	protected Map<Integer, Message> inboundMessages;
	protected NodeCore nodeCore;
	protected CorrelationListener correlationListener;
	protected String listenerFunctionName;
	protected ThreadManager threadManager;
	protected long start;
	protected long timeout;
	protected long expiry;
	protected volatile boolean expired;
	protected boolean delivering;
	
	public CorrelationEntry(NodeCore nc, int i, long to)
	{
		nodeCore = nc;
		id = i;
		sequence = 0;
		timeout = to;
		start = System.currentTimeMillis();
		expiry = start + to;
		expired = false;
		inboundMessages = new HashMap<Integer, Message>();
	}
	
	public synchronized void setListener(CorrelationListener cl, String fn, ThreadManager tm, long to)
	{
		timeout = to;
		start = System.currentTimeMillis();
		expiry = start + to;
		correlationListener = cl;
		listenerFunctionName = fn;
		threadManager = tm;
		drainInboundQueue();
	}
	
	public synchronized Message popNext() 
	{
		Message next = inboundMessages.get(sequence);
		if(next != null) {
			inboundMessages.remove(sequence);
			lastPoppedInboundMessage = next;
			sequence++;
		}
		return next;
	}
	
	public synchronized Message waitForNext(int to) throws InterruptedException
	{
		Message message = null;
		if(expired == false) {
			timeout = to;
			expiry = System.currentTimeMillis() + timeout;
			while(expired == false  &&  (message = popNext()) == null)
				wait();
		}
		return message;
	}

	public synchronized void keepAlive() {
		expiry = System.currentTimeMillis() + timeout;
	}

	public synchronized void push(Message msg) {
		int seq = msg.getCorrelationSequence();
		if(Logger.isLevel(Level.FINER)) Logger.finer("fb.correntry.received", new DataMap("id", id, "seq", seq));
		inboundMessages.put(seq, msg);
		lastReceivedInboundMessage = msg;
		expiry = System.currentTimeMillis() + timeout;
		drainInboundQueue();
		notifyAll();
	}
	
	
	/**
	 * Hands the inbound messages to the listener one at a time, in sequence: only one run per entry is
	 * queued at once, and it queues the run for the next message when it is done. Queuing one run per
	 * message made every message of a busy stream take a pool thread that then waited on the listener's
	 * lock, which could fill the whole pool, and the runs could take the lock out of order.
	 */
	public synchronized void drainInboundQueue() 
	{
		if(correlationListener != null && !delivering) 
			deliverNext();
	}
	
	private synchronized void deliverNext()
	{
		if(!expired) {
			final Message inboundMessage = popNext();
			delivering = inboundMessage != null;
			if(inboundMessage != null) {
				final DataMap logData = new DataMap("corr", id, "fn", listenerFunctionName);
				threadManager.enqueue(new Runnable() {
					public void run() {
						try {
							if(!expired) {
								correlationListener.correlatedResponseReceived(firstOutboundMessage, inboundMessage);
							} else {
								if(Logger.isLevel(Level.FINE)) Logger.finer("fb.correntry.deliveryskipped", new DataMap("corr", id, "fn", listenerFunctionName));
							}
						} finally {
							deliverNext();
						}
					}
				}, listenerFunctionName, logData);
			} 
		} else {
			delivering = false;
		}
	}
	
	public synchronized boolean checkExipred() 
	{
		long now = System.currentTimeMillis();
		if(expired == false && now > expiry) 
		{
			DataMap logMap = new DataMap("id", id, "nodeid", nodeCore.getNodeId(), "dur", (now - start), "exp", expiry, "start", start, "timeout", timeout, "listnerfunc", listenerFunctionName, "sequence", sequence);
			if(firstOutboundMessage != null) logMap.put("outmsg", firstOutboundMessage.getHeaderString());
			if(lastReceivedInboundMessage != null) logMap.put("lastrecvmsg", lastReceivedInboundMessage.getHeaderString());
			if(lastPoppedInboundMessage != null) logMap.put("lastpoppedmsg", lastPoppedInboundMessage.getHeaderString());
			Logger.warning("fb.correntry.expired", logMap);
			expired = true;
			if(correlationListener != null) {
				final DataMap logData = new DataMap("corr", id, "fn", listenerFunctionName);
				nodeCore.getCleanupThreads().enqueue(new Runnable() {
					public void run() {
						correlationListener.correlationTimedout(firstOutboundMessage);
					}
				}, listenerFunctionName, logData);
			}
			notifyAll();				
		}
		return expired;
	}
	
	public DataMap getStatus()
	{
		DataMap status = new DataMap();
		long now = System.currentTimeMillis();
		status.put("startSince", (now - start));
		status.put("expiryUntil", (expiry - now));
		if(listenerFunctionName != null)
			status.put("listenerFunctionName", listenerFunctionName);
		return status;
	}
}
