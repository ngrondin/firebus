package io.firebus;

import io.firebus.exceptions.FunctionErrorException;
import io.firebus.exceptions.FunctionTimeoutException;
import io.firebus.information.NodeInformation;
import io.firebus.information.StreamInformation;
import io.firebus.interfaces.StreamHandler;
import io.firebus.interfaces.StreamProvider;

//Verifies that a slow provider no longer consumes the whole request timeout,
//allowing a healthy provider to be reached within the overall budget.
public class StreamRequestBudgetTest
{
	protected static final String NETWORK = "firebustest_budget";

	public static void main(String[] args) throws Exception
	{
		Firebus slowNode = new Firebus(0, NETWORK, "testpassword");
		Firebus fastNode = new Firebus(0, NETWORK, "testpassword");
		Firebus requestor = null;
		try
		{
			slowNode.registerStreamProvider("db", new StreamProvider() {
				public Payload acceptStream(Payload payload, StreamEndpoint streamEndpoint) throws FunctionErrorException {
					try { Thread.sleep(8000); } catch(Exception e) {}
					streamEndpoint.setHandler(new StreamHandler() {
						public void receiveStreamData(Payload p) { streamEndpoint.send(new Payload("slow:" + p.getString())); }
						public void streamClosed() { }
						public void streamError(FunctionErrorException error) { }
					});
					return new Payload();
				}
				public StreamInformation getStreamInformation() { return null; }
				public int getStreamIdleTimeout() { return 10000; }
			}, 60);

			fastNode.registerStreamProvider("db", new StreamProvider() {
				public Payload acceptStream(Payload payload, StreamEndpoint streamEndpoint) throws FunctionErrorException {
					streamEndpoint.setHandler(new StreamHandler() {
						public void receiveStreamData(Payload p) { streamEndpoint.send(new Payload("fast:" + p.getString())); }
						public void streamClosed() { }
						public void streamError(FunctionErrorException error) { }
					});
					return new Payload();
				}
				public StreamInformation getStreamInformation() { return null; }
				public int getStreamIdleTimeout() { return 10000; }
			}, 60);

			requestor = new Firebus(0, NETWORK, "testpassword");
			requestor.addKnownNodeAddress("127.0.0.1", slowNode.nodeCore.getConnectionManager().getPort());
			requestor.addKnownNodeAddress("127.0.0.1", fastNode.nodeCore.getConnectionManager().getPort());

			//Pre-seed the directory so the slow node is the first candidate tried
			NodeInformation slowNi = requestor.nodeCore.getDirectory().getOrCreateNodeInformation(slowNode.nodeCore.getNodeId());
			slowNi.addAddress(new Address("127.0.0.1", slowNode.nodeCore.getConnectionManager().getPort()));
			slowNi.addFunctionInformation("db", new StreamInformation(slowNi, "db"));

			waitForConnection(requestor, slowNode.nodeCore.getNodeId());
			waitForConnection(requestor, fastNode.nodeCore.getNodeId());

			long start = System.currentTimeMillis();
			StreamEndpoint endpoint = null;
			try {
				endpoint = requestor.requestStream("db", new Payload("hello"), 5000);
			} catch(FunctionErrorException e) {
				throw new AssertionError("Request should have succeeded via the fast provider but failed: " + e.getMessage());
			}
			long dur = System.currentTimeMillis() - start;
			check(endpoint != null, "Expected a stream endpoint");
			check(dur < 4000, "Request took " + dur + "ms; the slow provider should have been skipped in favour of the fast one");

			endpoint.close();
			System.out.println("StreamRequestBudgetTest OK (" + dur + "ms)");
		}
		finally
		{
			if(requestor != null) requestor.close();
			slowNode.close();
			fastNode.close();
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
