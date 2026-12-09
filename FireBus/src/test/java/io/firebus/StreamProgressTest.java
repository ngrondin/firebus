package io.firebus;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.firebus.exceptions.FunctionErrorException;
import io.firebus.information.StreamInformation;
import io.firebus.interfaces.StreamHandler;
import io.firebus.interfaces.StreamProvider;

//Verifies the progress handshake: a provider that acknowledges the request immediately
//(MSGTYPE_PROGRESS) but accepts slowly is waited on instead of being skipped, and the
//post-accept sequences line up, so stream data and close still flow end to end.
public class StreamProgressTest
{
	protected static final String NETWORK = "firebustest_progress";

	public static void main(String[] args) throws Exception
	{
		Firebus provider = new Firebus(0, NETWORK, "testpassword");
		Firebus requestor = null;
		try
		{
			provider.registerStreamProvider("db", new StreamProvider() {
				public Payload acceptStream(Payload payload, StreamEndpoint streamEndpoint) throws FunctionErrorException {
					//Accept takes longer than the 500ms per-candidate probe: without the progress
					//acknowledgement the requestor would give up on this provider.
					try { Thread.sleep(2000); } catch(Exception e) {}
					streamEndpoint.setHandler(new StreamHandler() {
						public void receiveStreamData(Payload p) { streamEndpoint.send(new Payload("echo:" + p.getString())); }
						public void streamClosed() { }
						public void streamError(FunctionErrorException error) { }
					});
					return new Payload();
				}
				public StreamInformation getStreamInformation() { return null; }
				public int getStreamIdleTimeout() { return 10000; }
			}, 60);

			requestor = new Firebus(0, NETWORK, "testpassword");
			requestor.addKnownNodeAddress("127.0.0.1", provider.nodeCore.getConnectionManager().getPort());
			waitForConnection(requestor, provider.nodeCore.getNodeId());

			long start = System.currentTimeMillis();
			StreamEndpoint endpoint = null;
			try {
				endpoint = requestor.requestStream("db", new Payload("hello"), 10000);
			} catch(FunctionErrorException e) {
				throw new AssertionError("Request should have succeeded via the slow provider but failed: " + e.getMessage());
			}
			long dur = System.currentTimeMillis() - start;
			check(endpoint != null, "Expected a stream endpoint");
			check(dur >= 1500, "Request came back in " + dur + "ms; the provider acknowledged with progress, so it should have been waited on rather than skipped");

			//End to end data check: a chunk only arrives if the post-accept sequences line up
			//(the endpoint's first outbound message must start where the requestor's entry expects it).
			final CountDownLatch gotData = new CountDownLatch(1);
			final String[] received = new String[1];
			endpoint.setHandler(new StreamHandler() {
				public void receiveStreamData(Payload payload) {
					received[0] = payload.getString();
					gotData.countDown();
				}
				public void streamClosed() { }
				public void streamError(FunctionErrorException error) { }
			});
			endpoint.send(new Payload("ping"));
			check(gotData.await(5, TimeUnit.SECONDS), "No stream data received after sending a chunk");
			check("echo:ping".equals(received[0]), "Expected an echoed chunk, got: " + received[0]);

			endpoint.close();
			Thread.sleep(500);
			System.out.println("StreamProgressTest OK (accept took " + dur + "ms)");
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

	protected static void check(boolean condition, String message)
	{
		if(!condition)
			throw new AssertionError(message);
	}
}
