package io.firebus;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.firebus.exceptions.FunctionErrorException;
import io.firebus.information.StreamInformation;
import io.firebus.interfaces.StreamHandler;
import io.firebus.interfaces.StreamProvider;

//Verifies that correlation expiry cleanup still runs when the stream pool is exhausted.
//During the Dec 9 incident the expiry callback (which closes orphaned streams and releases
//the callers waiting on them) was queued on the same stream pool that was jammed with stuck
//delivery tasks, so cleanup could never run and the node hung until reboot. Cleanup now
//runs on a dedicated pool that never carries delivery work, so expiry handling stays
//possible under total pool starvation.
public class StreamExpiryCleanupTest
{
	protected static final String NETWORK = "firebustest_expirycleanup";
	protected static final int IDLE_TIMEOUT = 1000; // provider entry idle timeout: expires quickly after the last message

	public static void main(String[] args) throws Exception
	{
		Firebus provider = new Firebus(0, NETWORK, "testpassword");
		Firebus requestor = null;
		final CountDownLatch release = new CountDownLatch(1);
		try
		{
			final StreamEndpoint[] providerEndpoint = new StreamEndpoint[1];
			provider.registerStreamProvider("db", new StreamProvider() {
				public Payload acceptStream(Payload payload, StreamEndpoint streamEndpoint) {
					providerEndpoint[0] = streamEndpoint;
					return new Payload();
				}
				public StreamInformation getStreamInformation() { return null; }
				public int getStreamIdleTimeout() { return IDLE_TIMEOUT; }
			}, 60);

			requestor = new Firebus(0, NETWORK, "testpassword");
			requestor.addKnownNodeAddress("127.0.0.1", provider.nodeCore.getConnectionManager().getPort());
			waitForConnection(requestor, provider.nodeCore.getNodeId());

			StreamEndpoint endpoint = requestor.requestStream("db", new Payload(), 5000);
			endpoint.setHandler(new StreamHandler() {
				public void receiveStreamData(Payload p) { }
				public void streamClosed() { }
				public void streamError(FunctionErrorException error) { }
			});

			//Exhaust the provider's stream pool: shrink it to two threads and block both with
			//runnables that survive the pool's expiry interrupts (a plain await would be
			//interrupted after the pool's 10s default timeout and free the thread).
			provider.setStreamThreadCount(2, 2);
			for(int i = 0; i < 4; i++) {
				provider.nodeCore.getStreamThreads().enqueue(new Runnable() {
					public void run() {
						while(true) {
							try {
								if(release.await(500, TimeUnit.MILLISECONDS))
									return;
							} catch(InterruptedException e) {
								//Keep holding the thread: the pool must stay exhausted for the test
							}
						}
					}
				}, "test");
			}
			Thread.sleep(500); // let the blockers take both threads

			//Send one message so the provider's correlation entry is fresh, then go silent:
			//the entry expires IDLE_TIMEOUT after the last push.
			endpoint.send(new Payload("next"));

			//The expiry cleanup must close the provider's endpoint even though the provider's
			//stream pool is exhausted: before the fix, the cleanup task was queued behind the
			//blockers and never ran.
			boolean providerClosed = false;
			long deadline = System.currentTimeMillis() + 8000;
			while(System.currentTimeMillis() < deadline) {
				if(providerEndpoint[0].isClosed()) {
					providerClosed = true;
					break;
				}
				Thread.sleep(100);
			}
			check(providerClosed, "Provider endpoint was not closed by the expiry cleanup - the cleanup is queued on the exhausted stream pool");

			//The requestor learns of the close through its (healthy) stream pool.
			boolean requestorClosed = false;
			deadline = System.currentTimeMillis() + 8000;
			while(System.currentTimeMillis() < deadline) {
				if(endpoint.isClosed()) {
					requestorClosed = true;
					break;
				}
				Thread.sleep(100);
			}
			check(requestorClosed, "Requestor endpoint was not closed after the provider's expiry cleanup closed the stream");

			System.out.println("StreamExpiryCleanupTest OK (expiry cleanup runs while the stream pool is exhausted)");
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