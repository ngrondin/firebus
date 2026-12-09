package io.firebus;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;

import io.firebus.data.DataMap;
import io.firebus.interfaces.StreamProvider;
import io.firebus.logging.Level;
import io.firebus.logging.Logger;

public class StreamManager extends ExecutionManager {
	protected HashMap<String, FunctionEntry> streams;
	
	
	public StreamManager(NodeCore nc)
	{
		super(nc);
		streams = new HashMap<String, FunctionEntry>();
	}	
	
	public void addStream(String name, StreamProvider s, int mc)
	{
		if(Logger.isLevel(Level.FINE)) Logger.fine("fb.stream.manager.add", new DataMap("stream", name));
		FunctionEntry e = streams.get(name);
		if(e == null)
		{
			e = new FunctionEntry(name, s, mc);
			streams.put(name, e);
		}
	}
	
	public void removeStream(String name)
	{
		if(Logger.isLevel(Level.FINE)) Logger.fine("fb.stream.manager.remove", new DataMap("stream", name));
		if(streams.containsKey(name))
			streams.remove(name);
	}
	
	public boolean hasStream(String n)
	{
		return streams.containsKey(n);
	}
	
	protected List<FunctionEntry> getFunctionEntries() {
		List<FunctionEntry> list = new ArrayList<FunctionEntry>();
		Iterator<String> it = streams.keySet().iterator();
		while(it.hasNext())
			list.add(streams.get(it.next()));
		return list;
	}

	protected FunctionEntry getFunctionEntry(String name) {
		return streams.get(name);
	}


	public void connectStream(Message msg)
	{
		String name = msg.getSubject();
		FunctionEntry fe = streams.get(name);
		Payload inPayload = msg.getPayload();
		if(fe != null)
		{
			long executionId = fe.getExecutionId();
			if(executionId != -1) 
			{
				//Tell the requestor that this provider has the request and is working on it, so it
				//keeps waiting on this candidate instead of giving up on the short per-candidate probe.
				//Sequence map for this stream: 0 = PROGRESS, 1 = STREAMACCEPT/STREAMERROR, 2+ = STREAMDATA.
				sendMessage(msg.getOriginatorId(), msg.getCorrelation(), 0, Message.MSGTYPE_PROGRESS, msg.getSubject(), new Payload());
				nodeCore.getServiceThreads().enqueue(new Runnable() {
					public void run() {
						if(Logger.isLevel(Level.FINE)) Logger.fine("fb.stream.manager.requesting", new DataMap("stream", name, "corr", msg.getCorrelation()));
						StreamProvider streamProvider = (StreamProvider)fe.function;
						long idleTimeout = streamProvider.getStreamIdleTimeout();
						CorrelationEntry corrEntry = nodeCore.getCorrelationManager().createEntry(idleTimeout);
						int localCorrelationId = corrEntry.id;
						//The requestor consumes sequence 0 (PROGRESS) and 1 (STREAMACCEPT) before the
						//endpoint takes over, so the endpoint's first outbound message must start at 2.
						StreamEndpoint streamEndpoint = new StreamEndpoint(nodeCore, name, localCorrelationId, msg.getCorrelation(), 2, msg.getOriginatorId());
						streamEndpoint.setRequestPayload(inPayload);
						try
						{
							Payload acceptPayload = streamProvider.acceptStream(inPayload, streamEndpoint);
							streamEndpoint.setAcceptPayload(acceptPayload);
							if(Logger.isLevel(Level.FINE)) Logger.fine("fb.stream.manager.accepted", new DataMap("stream", name, "corr", msg.getCorrelation()));
							if(acceptPayload == null)
								acceptPayload = new Payload();
							acceptPayload.metadata.put("correlationid", String.valueOf(localCorrelationId));
							acceptPayload.metadata.put("timeout", String.valueOf(idleTimeout));
							nodeCore.getCorrelationManager().setListenerOnEntry(localCorrelationId, streamEndpoint, fe.getName(), nodeCore.getStreamThreads(), idleTimeout);
							sendMessage(msg.getOriginatorId(), msg.getCorrelation(), 1, Message.MSGTYPE_STREAMACCEPT, msg.getSubject(), acceptPayload);
							streamEndpoint.activate();
						}
						catch(Exception e)
						{
							//The entry never gets a listener on this path, so without removing it here it
							//would sit around until its idle timeout, and the accept failure would be silent.
							nodeCore.getCorrelationManager().removeEntry(localCorrelationId);
							Logger.severe("fb.stream.manager.acceptfailed", new DataMap("stream", name, "corr", msg.getCorrelation(), "localcorr", localCorrelationId), e);
							sendError(e, msg.getOriginatorId(), msg.getCorrelation(), 1, Message.MSGTYPE_STREAMERROR,  msg.getSubject());
						}

						fe.releaseExecutionId(executionId);
					}
				}, fe.getName(), executionId);
			} else {
				Logger.info("fb.stream.manager.maxreached", new DataMap("stream", name, "corr", msg.getCorrelation(), "count", fe.getExecutionCount()));
				sendMessage(msg.getOriginatorId(), msg.getCorrelation(), 0, Message.MSGTYPE_FUNCTIONUNAVAILABLE, msg.getSubject(), "Maximum concurrent functions running");
			}
		}	
		else
		{
			Logger.severe("fb.stream.manager.nofunction", new DataMap("stream", name), null);
			sendMessage(msg.getOriginatorId(), msg.getCorrelation(), 0, Message.MSGTYPE_FUNCTIONUNAVAILABLE, msg.getSubject(), "No such function registered in this node");
		}
	}
	
	


}
