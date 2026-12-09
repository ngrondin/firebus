package io.firebus;

import io.firebus.exceptions.FunctionErrorException;
import io.firebus.information.StreamInformation;
import io.firebus.interfaces.StreamHandler;
import io.firebus.interfaces.StreamProvider;

//Verifies that when a provider is at its maximum concurrent executions,
//the requestor reports "unavailable" instead of the misleading "could not be found".
//Under the progress handshake, the request that got the slot is acknowledged and the
//provider keeps working on it, so that request times out honestly once the overall
//budget expires instead of being retried until the budget runs out.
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
			//Which request reaches the provider first is a race, so the outcomes must be checked
			//independently of which thread got which message
			boolean firstUnavailable = messages[0].contains("unavailable");
			boolean secondUnavailable = messages[1].contains("unavailable");
			check(firstUnavailable || secondUnavailable, "The rejected request should report unavailable, got: [" + messages[0] + "] [" + messages[1] + "]");
			String rejected = firstUnavailable ? messages[0] : messages[1];
			String slotHolder = firstUnavailable ? messages[1] : messages[0];
			check(!slotHolder.contains("unavailable"), "The request holding the slot should not report unavailable, got: " + slotHolder);
			check(slotHolder.contains("timed out"), "The request holding the slot should have timed out after the provider acknowledged it with progress, got: " + slotHolder);
			check(!messages[0].contains("could not be found") && !messages[1].contains("could not be found"), "Neither message should say 'could not be found': [" + messages[0] + "] [" + messages[1] + "]");

			System.out.println("StreamUnavailableTest OK: rejected=[" + rejected + "] slotHolder=[" + slotHolder + "]");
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
