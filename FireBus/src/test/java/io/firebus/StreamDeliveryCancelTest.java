package io.firebus;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.firebus.exceptions.FunctionErrorException;
import io.firebus.information.StreamInformation;
import io.firebus.interfaces.StreamHandler;
import io.firebus.interfaces.StreamProvider;

//Verifies that a dead provider-side stream stops attracting work: when the correlation entry
//expires (the stream is orphaned - the requestor is gone or too slow), delivery tasks queued
//behind the running one must not run, and the delivery chain must not queue further messages.
//Before the cancellation check, every queued "next" still took a pool thread and did database
//work for a stream nobody was listening to - the orphaned-stream amplification of the Dec 8
//incident, where the expiry callback itself could not run because it queued on the jammed pool.
public class StreamDeliveryCancelTest
{
	protected static final String NETWORK = "firebustest_delivercancel";
	protected static final int IDLE_TIMEOUT = 500; // provider entry idle timeout: expires quickly after the last message
	protected static final int MESSAGE_COUNT = 5;

	public static void main(String[] args) throws Exception
	{
		Firebus provider = new Firebus(0, NETWORK, "testpassword");
		Firebus requestor = null;
		final CountDownLatch release = new CountDownLatch(1);
		try
		{
			final AtomicInteger handlerCalls = new AtomicInteger();
			provider.registerStreamProvider("db", new StreamProvider() {
				public Payload acceptStream(Payload payload, StreamEndpoint streamEndpoint) throws FunctionErrorException {
					streamEndpoint.setHandler(new StreamHandler() {
						public void receiveStreamData(Payload p) {
							handlerCalls.incrementAndGet();
							//Hold the delivery task so the remaining messages queue up in the entry
							//while the entry's idle expiry passes.
							try { release.await(30, TimeUnit.SECONDS); } catch(InterruptedException e) { }
						}
						public void streamClosed() { }
						public void streamError(FunctionErrorException error) { }
					});
					return new Payload();
				}
				public StreamInformation getStreamInformation() { return null; }
				public int getStreamIdleTimeout() { return IDLE_TIMEOUT; }
			}, 60);

			requestor = new Firebus(0, NETWORK, "testpassword");
			requestor.addKnownNodeAddress("127.0.0.1", provider.nodeCore.getConnectionManager().getPort());
			waitForConnection(requestor, provider.nodeCore.getNodeId());

			StreamEndpoint endpoint = requestor.requestStream("db", new Payload("hello"), 5000);
			check(endpoint != null, "Expected a stream endpoint");
			endpoint.setHandler(new StreamHandler() {
				public void receiveStreamData(Payload p) { }
				public void streamClosed() { }
				public void streamError(FunctionErrorException error) { }
			});

			//The first message takes the delivery task (and blocks it in the handler);
			//the rest queue in the entry's inbound map. Each push resets the entry's idle expiry.
			for(int i = 0; i < MESSAGE_COUNT; i++)
				endpoint.send(new Payload("next"));

			//Wait past the idle expiry (500ms after the last push): the entry expires on the
			//correlation manager thread. The expiry callback (close -> STREAMEND) runs on the
			//dedicated cleanup pool, so it completes even while the delivery task is still
			//blocked - the lock contention that made cleanup impossible during the Dec 8/9
			//incidents is gone.
			Thread.sleep(1500);

			//Let the blocked delivery task finish. With the cancellation check the queued messages
			//must not be delivered afterwards (without it the chain drains all of them), and the
			//expiry callback can then take the lock and close the stream for real.
			release.countDown();
			Thread.sleep(750);
			check(handlerCalls.get() == 1, "Expected only the first message to be delivered, but the handler ran " + handlerCalls.get() + " time(s)");
			check(endpoint.isClosed(), "Requestor endpoint should have been closed by the provider's expiry callback");
			System.out.println("StreamDeliveryCancelTest OK (queued deliveries cancelled after entry expiry)");
		}
		finally
		{
			release.countDown();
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
