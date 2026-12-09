package io.firebus;

import java.util.List;

import io.firebus.exceptions.FunctionErrorException;
import io.firebus.information.StreamInformation;
import io.firebus.interfaces.StreamProvider;

//Verifies that when acceptStream throws, the failure is reported to the requestor as a
//stream error, and the provider-side correlation entry for the failed stream is removed
//immediately instead of sitting around until its idle timeout with no listener.
public class StreamAcceptErrorTest
{
	protected static final String NETWORK = "firebustest_accepterror";
	protected static final int IDLE_TIMEOUT = 3000;

	public static void main(String[] args) throws Exception
	{
		Firebus provider = new Firebus(0, NETWORK, "testpassword");
		Firebus requestor = null;
		try
		{
			provider.registerStreamProvider("db", new StreamProvider() {
				public Payload acceptStream(Payload payload, StreamEndpoint streamEndpoint) throws FunctionErrorException {
					throw new FunctionErrorException("accept boom");
				}
				public StreamInformation getStreamInformation() { return null; }
				public int getStreamIdleTimeout() { return IDLE_TIMEOUT; }
			}, 60);

			requestor = new Firebus(0, NETWORK, "testpassword");
			requestor.addKnownNodeAddress("127.0.0.1", provider.nodeCore.getConnectionManager().getPort());
			waitForConnection(requestor, provider.nodeCore.getNodeId());
			Thread.sleep(500); //Let any connection-time correlation traffic settle

			int baseline = provider.nodeCore.getCorrelationManager().getEntryList().size();

			String failure = null;
			try {
				requestor.requestStream("db", new Payload("hello"), 5000);
			} catch(FunctionErrorException e) {
				failure = e.getMessage();
			}
			check(failure != null && failure.contains("accept boom"), "Expected the accept failure to reach the requestor, got: " + failure);

			//The STREAMERROR is only sent after the entry cleanup, so by the time the requestor
			//sees the failure the entry must already be gone: it never gets a listener, so
			//without the cleanup it would sit around for the full idle timeout.
			check(provider.nodeCore.getCorrelationManager().getEntryList().size() == baseline,
				"Failed stream's correlation entry should have been removed immediately, entries: "
				+ describe(provider.nodeCore.getCorrelationManager().getEntryList()));

			//...and nothing should be left behind once the idle timeout would have fired
			Thread.sleep(IDLE_TIMEOUT + 500);
			check(provider.nodeCore.getCorrelationManager().getEntryList().size() == baseline,
				"No correlation entries should be left behind, entries: "
				+ describe(provider.nodeCore.getCorrelationManager().getEntryList()));

			System.out.println("StreamAcceptErrorTest OK");
		}
		finally
		{
			if(requestor != null) requestor.close();
			provider.close();
		}
	}

	protected static void waitForConnection(Firebus fb, int remoteNodeId) throws InterruptedException
	{
		long deadline = System.currentTimeMillis() + 15000;
		while(!fb.nodeCore.getConnectionManager().hasConnectionForNode(remoteNodeId) && System.currentTimeMillis() < deadline)
			Thread.sleep(200);
		check(fb.nodeCore.getConnectionManager().hasConnectionForNode(remoteNodeId), "No connection to node " + remoteNodeId);
	}

	protected static String describe(List<CorrelationEntry> entries)
	{
		StringBuilder sb = new StringBuilder();
		for(CorrelationEntry e: entries)
			sb.append("[").append(e.id).append(" timeout=").append(e.timeout).append("]");
		return sb.toString();
	}

	protected static void check(boolean condition, String message)
	{
		if(!condition)
			throw new AssertionError(message);
	}
}
