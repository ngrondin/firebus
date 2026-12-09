package io.firebus;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import io.firebus.exceptions.FunctionErrorException;
import io.firebus.information.StreamInformation;
import io.firebus.interfaces.StreamHandler;
import io.firebus.interfaces.StreamProvider;
import io.firebus.logging.Level;
import io.firebus.logging.Logger;

//Verifies that a stream delivery task is interrupted when it exceeds its task timeout (the
//pool default), instead of running forever and pinning the pool thread. The task timeout and
//its interrupt pre-date this change; this pins down that the interrupt actually reaches a
//blocked handler - the backstop for deliveries stuck on waits or locks. A delivery stuck on a
//socket read (the Dec 8 incident's getMore) is not freed by an interrupt at all: only the
//adapter's socket read timeout frees those, which is the other half of this fix.
public class StreamDeliveryTimeoutTest
{
	protected static final String NETWORK = "firebustest_deliverytimeout";
	protected static final long HANG_MS = 45000; // how long the blocked delivery would wait if not interrupted

	public static void main(String[] args) throws Exception
	{
		Logger.setLevel(Level.SEVERE);
		Firebus provider = new Firebus(0, NETWORK, "testpassword");
		Firebus requestor = null;
		try
		{
			final CountDownLatch interrupted = new CountDownLatch(1);
			final AtomicInteger deliveries = new AtomicInteger();
			final AtomicBoolean completedNormally = new AtomicBoolean(false);
			provider.registerStreamProvider("db", new StreamProvider() {
				public Payload acceptStream(Payload payload, StreamEndpoint streamEndpoint) throws FunctionErrorException {
					streamEndpoint.setHandler(new StreamHandler() {
						public void receiveStreamData(Payload p) {
							deliveries.incrementAndGet();
							//Block the delivery task well beyond its task timeout: only an interrupt can free it.
							Object lock = new Object();
							try {
								synchronized(lock) { lock.wait(HANG_MS); }
								completedNormally.set(true);
							} catch(InterruptedException e) {
								//Expected: the task timeout interrupt. This is what frees the pool thread.
								interrupted.countDown();
							}
						}
						public void streamClosed() { }
						public void streamError(FunctionErrorException error) { }
					});
					return new Payload();
				}
				public StreamInformation getStreamInformation() { return null; }
				public int getStreamIdleTimeout() { return 60000; }
			}, 60);

			requestor = new Firebus(0, NETWORK, "testpassword");
			requestor.addKnownNodeAddress("127.0.0.1", provider.nodeCore.getConnectionManager().getPort());
			waitForConnection(requestor, provider.nodeCore.getNodeId());

			StreamEndpoint endpoint = requestor.requestStream("db", new Payload("hello"), 5000);
			check(endpoint != null, "Expected a stream endpoint");
			//The delivery task timeout is the stream pool's default: read it so the test does not
			//depend on a hardcoded number.
			long deliveryTimeout = provider.nodeCore.getStreamThreads().getDefaultTimeout();
			endpoint.setHandler(new StreamHandler() {
				public void receiveStreamData(Payload p) { }
				public void streamClosed() { }
				public void streamError(FunctionErrorException error) { }
			});
			endpoint.send(new Payload("ping"));

			check(interrupted.await(deliveryTimeout + 8000, TimeUnit.MILLISECONDS), "Delivery task was not interrupted within " + (deliveryTimeout + 8000) + "ms (deliveries=" + deliveries.get() + ")");
			check(!completedNormally.get(), "Delivery task completed without an interrupt - it should have been interrupted at ~" + deliveryTimeout + "ms");
			check(deliveries.get() >= 1, "Expected at least one delivery attempt");
			System.out.println("StreamDeliveryTimeoutTest OK (delivery interrupted at ~" + deliveryTimeout + "ms, pool thread freed)");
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
