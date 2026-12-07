package io.firebus;

import io.firebus.exceptions.FunctionErrorException;
import io.firebus.information.StreamInformation;
import io.firebus.interfaces.StreamHandler;
import io.firebus.interfaces.StreamProvider;

//Verifies that when a provider is at its maximum concurrent executions,
//the requestor reports "unavailable" instead of the misleading "could not be found".
public class StreamUnavailableTest
{
	protected static final String NETWORK = "firebustest_unavailable";

	public static void main(String[] args) throws Exception
	{
		Firebus provider = new Firebus(0, NETWORK, "testpassword");
		Firebus requestor = null;
		try
		{
			provider.registerStreamProvider("db", new StreamProvider() {
				public Payload acceptStream(Payload payload, StreamEndpoint streamEndpoint) throws FunctionErrorException {
					//Hold the single execution slot for the duration of the test
					try { Thread.sleep(30000); } catch(Exception e) {}
					streamEndpoint.setHandler(new StreamHandler() {
						public void receiveStreamData(Payload p) { }
						public void streamClosed() { }
						public void streamError(FunctionErrorException error) { }
					});
					return new Payload();
				}
				public StreamInformation getStreamInformation() { return null; }
				public int getStreamIdleTimeout() { return 10000; }
			}, 1);

			requestor = new Firebus(0, NETWORK, "testpassword");
			requestor.addKnownNodeAddress("127.0.0.1", provider.nodeCore.getConnectionManager().getPort());
			long deadline = System.currentTimeMillis() + 15000;
			while(!requestor.nodeCore.getConnectionManager().hasConnectionForNode(provider.nodeCore.getNodeId()) && System.currentTimeMillis() < deadline)
				Thread.sleep(200);
			check(requestor.nodeCore.getConnectionManager().hasConnectionForNode(provider.nodeCore.getNodeId()), "No connection to provider");

			final String[] messages = new String[2];
			final Firebus req = requestor;
			Thread t1 = new Thread(new Runnable() {
				public void run() {
					try {
						req.requestStream("db", new Payload("a"), 6000);
						messages[0] = "NO EXCEPTION";
					} catch(Exception e) {
						messages[0] = e.getClass().getSimpleName() + ": " + e.getMessage();
					}
				}
			});
			Thread t2 = new Thread(new Runnable() {
				public void run() {
					try {
						req.requestStream("db", new Payload("b"), 6000);
						messages[1] = "NO EXCEPTION";
					} catch(Exception e) {
						messages[1] = e.getClass().getSimpleName() + ": " + e.getMessage();
					}
				}
			});
			t1.start();
			t2.start();
			t1.join(15000);
			t2.join(15000);

			check(messages[0] != null && messages[1] != null, "Both requests should have failed, got: [" + messages[0] + "] [" + messages[1] + "]");
			check(!"NO EXCEPTION".equals(messages[0]) && !"NO EXCEPTION".equals(messages[1]), "Expected both requests to fail: [" + messages[0] + "] [" + messages[1] + "]");
			check(messages[0].contains("unavailable"), "Message should report unavailable, got: " + messages[0]);
			check(messages[1].contains("unavailable"), "Message should report unavailable, got: " + messages[1]);
			check(!messages[0].contains("could not be found"), "Message should not say 'could not be found': " + messages[0]);

			System.out.println("StreamUnavailableTest OK: [" + messages[0] + "]");
		}
		finally
		{
			if(requestor != null) requestor.close();
			provider.close();
		}
	}

	protected static void check(boolean condition, String message)
	{
		if(!condition)
			throw new AssertionError(message);
	}
}
