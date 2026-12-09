package io.firebus;

import io.firebus.exceptions.FunctionErrorException;
import io.firebus.information.StreamInformation;
import io.firebus.interfaces.StreamHandler;
import io.firebus.interfaces.StreamProvider;

//Verifies the progress handshake semantics for slow providers: a provider that acknowledges
//the request within the per-candidate probe window (MSGTYPE_PROGRESS) but then accepts slowly
//is considered alive and is waited on for the rest of the overall budget, instead of being
//skipped in favour of a faster candidate. A candidate that does not respond at all within
//the probe window is still skipped (see GhostCandidateTest for candidate selection).
public class StreamRequestBudgetTest
{
	protected static final String NETWORK = "firebustest_budget";

	public static void main(String[] args) throws Exception
	{
		Firebus slowNode = new Firebus(0, NETWORK, "testpassword");
		Firebus requestor = null;
		try
		{
			slowNode.registerStreamProvider("db", new StreamProvider() {
				public Payload acceptStream(Payload payload, StreamEndpoint streamEndpoint) throws FunctionErrorException {
					//Acknowledged immediately with progress, but the accept itself is slow
					try { Thread.sleep(3000); } catch(Exception e) {}
					streamEndpoint.setHandler(new StreamHandler() {
						public void receiveStreamData(Payload p) { streamEndpoint.send(new Payload("slow:" + p.getString())); }
						public void streamClosed() { }
						public void streamError(FunctionErrorException error) { }
					});
					return new Payload("slow");
				}
				public StreamInformation getStreamInformation() { return null; }
				public int getStreamIdleTimeout() { return 10000; }
			}, 60);

			requestor = new Firebus(0, NETWORK, "testpassword");
			requestor.addKnownNodeAddress("127.0.0.1", slowNode.nodeCore.getConnectionManager().getPort());

			waitForConnection(requestor, slowNode.nodeCore.getNodeId());

			long start = System.currentTimeMillis();
			StreamEndpoint endpoint = null;
			try {
				endpoint = requestor.requestStream("db", new Payload("hello"), 10000);
			} catch(FunctionErrorException e) {
				throw new AssertionError("Request should have succeeded via the slow provider but failed: " + e.getMessage());
			}
			long dur = System.currentTimeMillis() - start;
			check(endpoint != null, "Expected a stream endpoint");
			check(dur >= 2500, "Request came back in " + dur + "ms; the provider acknowledged with progress, so it should have been waited on rather than given up on");
			check(dur < 10000, "Request took " + dur + "ms; it should have completed within the overall budget");
			check("slow".equals(endpoint.getAcceptPayload().getString()), "Expected the slow provider to have handled the request");

			endpoint.close();
			System.out.println("StreamRequestBudgetTest OK (" + dur + "ms)");
		}
		finally
		{
			if(requestor != null) requestor.close();
			slowNode.close();
		}
	}

	protected static void waitForConnection(Firebus fb, int remoteNodeId) throws InterruptedException
	{
		long deadline = System.currentTimeMillis() + 15000;
		while(!fb.nodeCore.getConnectionManager().hasConnectionForNode(remoteNodeId) && System.currentTimeMillis() < deadline)
			Thread.sleep(200);
		check(fb.nodeCore.getConnectionManager().hasConnectionForNode(remoteNodeId), "No connection to node " + remoteNodeId);
	}

	protected static void check(boolean condition, String message)
	{
		if(!condition)
			throw new AssertionError(message);
	}
}
