package io.firebus;

import java.util.ArrayList;
import java.util.List;

import io.firebus.exceptions.FunctionErrorException;
import io.firebus.interfaces.CorrelationListener;
import io.firebus.interfaces.StreamHandler;
import io.firebus.utils.Queue;

/**
 * Handler callbacks (receiveStreamData, streamError, streamClosed) are never invoked while
 * holding this endpoint's monitor. A handler callback routinely calls into other endpoints
 * (a data stream handler forwards payloads to the connection stream, a connection stream
 * close handler closes every data stream), so running callbacks under the monitor allowed
 * two delivery tasks to deadlock across endpoints (AB-BA): one held this endpoint's lock
 * while waiting for another endpoint's lock, the other held that lock while waiting for
 * this one. Monitor waits cannot be interrupted, so the pool's expiry interrupts could not
 * free them and the stream pool stayed exhausted until the node was rebooted (Dec 9
 * incident). State changes stay under the monitor; callbacks run once it is released.
 */
public class StreamEndpoint implements CorrelationListener {

	protected StreamHandler streamHandler;
	protected NodeCore nodeCore;
	protected String streamName;
	protected int localCorrelationId;
	protected int remoteCorrelationId;
	protected int remoteCorrelationSequence;
	protected int remoteNodeId;
	protected Queue<Message> preHandlerInQueue;
	protected Queue<Message> preActiveOutQueue;
	protected Payload requestPayload;
	protected Payload acceptPayload;
	protected volatile boolean active;
	protected volatile boolean closed;
	
	protected StreamEndpoint(NodeCore nc, String sn, int lc, int rc, int rcs, int rni) {
		nodeCore = nc;
		streamName = sn;
		localCorrelationId = lc;
		remoteCorrelationId = rc;
		remoteCorrelationSequence = rcs;
		remoteNodeId = rni;
		preHandlerInQueue = new Queue<Message>(100);
		preActiveOutQueue = new Queue<Message>(100);
		active = false;
		closed = false;
	}
	
	public void setRequestPayload(Payload p) {
		requestPayload = p;
	}
	
	public Payload getRequestPayload() {
		return requestPayload;
	}
	
	public void setAcceptPayload(Payload p) {
		acceptPayload = p;
	}
	
	public Payload getAcceptPayload() {
		return acceptPayload;
	}
	
	public boolean isActive() {
		return active;
	}
	
	public boolean isClosed() {
		return closed;
	}
	
	protected void activate() {
		boolean notifyClosed = false;
		synchronized(this) {
			active = true;
			while(preActiveOutQueue.getDepth() > 0) {
				Message outMsg = preActiveOutQueue.pop();
				notifyClosed |= _send(outMsg);
			}
		}
		if(notifyClosed)
			_notifyStreamClosed();
	}

	public void setHandler(StreamHandler sh) {
		List<Message> pending = null;
		synchronized(this) {
			streamHandler = sh;
			if(sh != null  &&  preHandlerInQueue.getDepth() > 0) {
				pending = new ArrayList<Message>();
				while(preHandlerInQueue.getDepth() > 0)
					pending.add(preHandlerInQueue.pop());
			}
		}
		if(pending != null) {
			for(Message inMsg : pending)
				_processInbound(sh, inMsg);
		}
	}
	
	private boolean _send(Message msg) {
		if(active) {
			msg.setCorrelation(remoteCorrelationId, remoteCorrelationSequence);
			remoteCorrelationSequence++;
			nodeCore.enqueue(msg);
			if(msg.getType() == Message.MSGTYPE_STREAMEND || msg.getType() == Message.MSGTYPE_STREAMERROR) //This is because the ep can be closed before activation, and so the closing needs to be deffered to when the message is sent.
			{
				closed = true;
				nodeCore.getCorrelationManager().removeEntry(localCorrelationId);
				return true;
			}
		} else {
			preActiveOutQueue.push(msg);
		}
		return false;
	}
	
	public void send(Payload payload) {
		synchronized(this) {
			if(!closed) {
				_send(new Message(remoteNodeId, nodeCore.getNodeId(), Message.MSGTYPE_STREAMDATA, streamName, payload));
			}
		}
	}

	public void close() {
		boolean notifyClosed = false;
		synchronized(this) {
			if(!closed) {
				notifyClosed = _send(new Message(remoteNodeId, nodeCore.getNodeId(), Message.MSGTYPE_STREAMEND, streamName, null));
			}
		}
		if(notifyClosed)
			_notifyStreamClosed();
	}
	
	public void error(FunctionErrorException error) {
		boolean notifyClosed = false;
		synchronized(this) {
			if(!closed) {
				Payload payload = new Payload(error.getMessage());
				payload.metadata.put("errorcode", String.valueOf(error.getErrorCode()));
				notifyClosed = _send(new Message(remoteNodeId, nodeCore.getNodeId(), Message.MSGTYPE_STREAMERROR, streamName, payload));
			}
		}
		if(notifyClosed)
			_notifyStreamClosed();
	}
	
	/** Restarts this end's idle timeout, for a handler that is busy for a while without receiving anything. */
	public void keepAlive() {
		CorrelationEntry entry = nodeCore.getCorrelationManager().getEntry(localCorrelationId);
		if(entry != null)
			entry.keepAlive();
	}
	
	public void correlatedResponseReceived(Message outMsg, Message inMsg) {
		StreamHandler sh;
		synchronized(this) {
			sh = streamHandler;
			if(sh == null) {
				preHandlerInQueue.push(inMsg);
				return;
			}
		}
		_processInbound(sh, inMsg);
	}
	
	private void _processInbound(StreamHandler sh, Message inMsg) {
		switch(inMsg.getType()) {
		case Message.MSGTYPE_STREAMDATA:
			sh.receiveStreamData(inMsg.getPayload());
			break;
		case Message.MSGTYPE_STREAMEND:
			_disconnect();
			break;
		case Message.MSGTYPE_STREAMERROR:
			String errorMessage = inMsg.getPayload().getString();
			String errorCodeStr = inMsg.getPayload().metadata.get("errorcode");
			int errorCode = errorCodeStr != null ? Integer.parseInt(errorCodeStr) : 0;
			sh.streamError(new FunctionErrorException(errorMessage, errorCode));
			_disconnect();
			break;	
		}
	}

	private void _disconnect() {
		StreamHandler sh;
		synchronized(this) {
			closed = true;
			nodeCore.getCorrelationManager().removeEntry(localCorrelationId);
			sh = streamHandler;
		}
		if(sh != null)
			sh.streamClosed();
	}
	
	private void _notifyStreamClosed() {
		StreamHandler sh;
		synchronized(this) {
			sh = streamHandler;
		}
		if(sh != null)
			sh.streamClosed();
	}
	
	public void correlationTimedout(Message outMsg) {
		close();
	}
	
	public String toString() {
		return remoteNodeId + "." + remoteCorrelationId + " -> " + nodeCore.getNodeId() + "." + localCorrelationId;
	}
}
