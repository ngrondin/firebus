package io.firebus;

import java.util.ArrayList;

import io.firebus.data.DataMap;
import io.firebus.exceptions.FunctionErrorException;
import io.firebus.exceptions.FunctionTimeoutException;
import io.firebus.information.FunctionInformation;
import io.firebus.interfaces.StreamRequestor;
import io.firebus.logging.Level;
import io.firebus.logging.Logger;

public class StreamRequest
{
	protected static int perCandidateTimeout = 500; // Time to wait for the first response (PROGRESS or STREAMACCEPT) from a single provider before trying the next candidate
	protected NodeCore nodeCore;
	protected String streamName;
	protected Payload requestPayload;
	protected int subTimeout;
	protected long expiry;
	protected StreamRequestor requestor;
	protected String requestorFunctionName;
	protected String errorMessage;
	protected FunctionInformation functionInformation;

	public StreamRequest(NodeCore nc, String sn, Payload p, String rfn, int t)
	{
		nodeCore = nc;
		streamName = sn;
		requestPayload = p;
		errorMessage = null;
		requestorFunctionName = rfn;
		subTimeout = t;
		expiry = System.currentTimeMillis() + subTimeout;
	}
	
	public StreamEndpoint initiate() throws FunctionErrorException, FunctionTimeoutException
	{
		try {
			if(Logger.isLevel(Level.FINE)) Logger.fine("fb.stream.request.start", new DataMap("name", streamName));
			StreamEndpoint streamEndpoint = null;
			FunctionInformation lastRequestedFunction = null;
			FunctionFinder functionFinder = new FunctionFinder(nodeCore, streamName);
			int candidatesSeen = 0;
			int unavailableCount = 0;
			ArrayList<Integer> noResponseNodeIds = new ArrayList<Integer>();
			while(streamEndpoint == null  &&  System.currentTimeMillis() < expiry)
			{
				long remaining = expiry - System.currentTimeMillis();
				functionFinder.setMaxWait(remaining);
				functionInformation = functionFinder.findNext();
				if(functionInformation != null)
				{
					candidatesSeen++;
					if(functionInformation == lastRequestedFunction)
						try{ Thread.sleep(Math.min(1000, Math.max(0, expiry - System.currentTimeMillis())));} catch(Exception e) {}

					lastRequestedFunction = functionInformation;
					remaining = expiry - System.currentTimeMillis();
					if(remaining <= 0)
						break;
					int wait = (int)Math.min(perCandidateTimeout, remaining);
					if(Logger.isLevel(Level.FINER)) Logger.finer("fb.stream.request.send", new DataMap("node", functionInformation.getNodeId()));
					Message reqMsg = new Message(functionInformation.getNodeId(), nodeCore.getNodeId(), Message.MSGTYPE_REQUESTSTREAM, streamName, requestPayload);
					int correlation = nodeCore.getCorrelationManager().send(reqMsg, wait);
					Message respMsg = nodeCore.getCorrelationManager().waitForResponse(correlation, wait);
					if(respMsg != null)
					{
						while(respMsg != null  &&  System.currentTimeMillis() < expiry)
						{
							if(respMsg.getType() == Message.MSGTYPE_STREAMERROR)
							{
								errorMessage = respMsg.getPayload().getString();
								String errorCodeStr = respMsg.getPayload().metadata.get("errorcode");
								int errorCode = errorCodeStr != null ? Integer.parseInt(errorCodeStr) : 0;
								functionInformation.returnedError();
								throw new FunctionErrorException(errorMessage, errorCode);
							}
							else if(respMsg.getType() == Message.MSGTYPE_FUNCTIONUNAVAILABLE)
							{
								if(Logger.isLevel(Level.FINER)) Logger.finer("fb.stream.request.unavailable", new DataMap("stream", streamName, "node", functionInformation.getNodeId()));
								functionInformation.wasUnavailable();
								unavailableCount++;
								break;
							}
							else if(respMsg.getType() == Message.MSGTYPE_STREAMACCEPT)
							{
								Payload acceptPayload = respMsg.getPayload();
								int remoteCorrelation = Integer.parseInt(acceptPayload.metadata.get("correlationid"));
								int idleTimeout = Integer.parseInt(acceptPayload.metadata.get("timeout")) + 2000; //This is to let the stream server expire first
								streamEndpoint = new StreamEndpoint(nodeCore, streamName, correlation, remoteCorrelation, 0, functionInformation.getNodeId());
								streamEndpoint.setAcceptPayload(acceptPayload);
								streamEndpoint.setRequestPayload(requestPayload);
								nodeCore.getCorrelationManager().setListenerOnEntry(correlation, streamEndpoint, requestorFunctionName, nodeCore.getStreamThreads(), idleTimeout);
								streamEndpoint.activate();
								functionInformation.wasSuccesful();
								break;
							}
							else if(respMsg.getType() == Message.MSGTYPE_PROGRESS)
							{
								//The provider has the request and is working on it: stay with this candidate
								//and wait for the stream accept for the rest of the overall budget, instead
								//of giving up on the short per-candidate probe timeout.
								if(Logger.isLevel(Level.FINER)) Logger.finer("fb.stream.request.progress", new DataMap("stream", streamName, "node", functionInformation.getNodeId(), "corr", reqMsg.getCorrelation()));
								functionInformation.returnedProgress();
								respMsg = nodeCore.getCorrelationManager().waitForResponse(correlation, (int)Math.max(0, expiry - System.currentTimeMillis()));
							}

							if(System.currentTimeMillis() > expiry)
							{
								if(Logger.isLevel(Level.FINER)) Logger.finer("fb.stream.request.timeout", new DataMap("stream", streamName, "node", functionInformation.getNodeId(), "corr", reqMsg.getCorrelation()));
								functionInformation.timedOutWhileExecuting();
								throw new FunctionTimeoutException("Stream request " + streamName + " has timed out while executing (corr: " + reqMsg.getCorrelation() + ")");
							}
						}
					}
					else
					{
						if(Logger.isLevel(Level.FINER)) Logger.finer("fb.stream.request.noresp", new DataMap("stream", streamName, "node", functionInformation.getNodeId(), "corr", reqMsg.getCorrelation()));
						functionInformation.didNotRespond();
						noResponseNodeIds.add(functionInformation.getNodeId());
					}
				}
			}

			if(streamEndpoint != null)
				return streamEndpoint;
			else
				throw new FunctionTimeoutException(buildFailureMessage(candidatesSeen, unavailableCount, noResponseNodeIds));
		} catch(InterruptedException e) {
			throw new FunctionTimeoutException("Stream request for " + streamName + " was interrupted");
		}
	}

	protected String buildFailureMessage(int candidatesSeen, int unavailableCount, ArrayList<Integer> noResponseNodeIds)
	{
		if(candidatesSeen == 0)
			return "Stream " + streamName + " could not be found";
		if(unavailableCount > 0)
			return "Stream " + streamName + " is unavailable: " + unavailableCount + " attempt(s) rejected because provider(s) are at maximum concurrent executions";
		return "Stream " + streamName + " request timed out waiting for provider node(s) " + noResponseNodeIds + " to respond within " + subTimeout + "ms";
	}
	
}
