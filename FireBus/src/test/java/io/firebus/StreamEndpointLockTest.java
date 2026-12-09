package io.firebus;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.firebus.exceptions.FunctionErrorException;
import io.firebus.information.StreamInformation;
import io.firebus.interfaces.StreamHandler;
import io.firebus.interfaces.StreamProvider;

//Verifies that handler callbacks never run while holding the endpoint monitor. During the
//Dec 9 incident two delivery tasks deadlocked across endpoint monitors (AB-BA): a data
//stream delivery task held the data endpoint's lock while its handler forwarded payloads
//to the connection stream endpoint, and the connection stream's STREAMEND delivery task
//held the connection endpoint's lock while its handler closed every data stream endpoint.
//Monitor waits cannot be interrupted, so the stream pool's expiry interrupts could not free
//them and the pool stayed exhausted until the node was rebooted. Each part below blocks a
//handler callback and checks that another thread can still operate on the endpoint
//(close/send) - which was impossible while the callback held the monitor.
public class StreamEndpointLockTest
{
	protected static final String NETWORK = "firebustest_endpointlock";

	public static void main(String[] args) throws Exception
	{
		Firebus provider = new Firebus(0, NETWORK, "testpassword");
		Firebus requestor = null;
		try
		{
			requestor = new Firebus(0, NETWORK, "testpassword");
			requestor.addKnownNodeAddress("127.0.0.1", provider.nodeCore.getConnectionManager().getPort());
			waitForConnection(requestor, provider.nodeCore.getNodeId());

			testDataCallbackDoesNotHoldLock(provider, requestor);
			testRemoteEndCallbackDoesNotHoldLock(provider, requestor);
			testLocalCloseCallbackDoesNotHoldLock(provider, requestor);

			System.out.println("StreamEndpointLockTest OK (handler callbacks run outside the endpoint monitor)");
		}
		finally
		{
			if(requestor != null) requestor.close();
			provider.close();
		}
	}

	//The data delivery task runs receiveStreamData (blocked here) while another thread
	//closes the endpoint: close() must not wait behind the callback's monitor.
	protected static void testDataCallbackDoesNotHoldLock(Firebus provider, Firebus requestor) throws Exception
	{
		final StreamEndpoint[] providerEndpoint = new StreamEndpoint[1];
		provider.registerStreamProvider("lock1", new StreamProvider() {
			public Payload acceptStream(Payload payload, StreamEndpoint streamEndpoint) {
				providerEndpoint[0] = streamEndpoint;
				return new Payload();
			}
			public StreamInformation getStreamInformation() { return null; }
			public int getStreamIdleTimeout() { return 10000; }
		}, 60);

		final CountDownLatch callbackEntered = new CountDownLatch(1);
		final CountDownLatch releaseCallback = new CountDownLatch(1);
		final AtomicInteger dataCalls = new AtomicInteger();
		StreamEndpoint endpoint = requestor.requestStream("lock1", new Payload(), 5000);
		endpoint.setHandler(new StreamHandler() {
			public void receiveStreamData(Payload p) {
				dataCalls.incrementAndGet();
				callbackEntered.countDown();
				try { releaseCallback.await(30, TimeUnit.SECONDS); } catch(InterruptedException e) { }
			}
			public void streamClosed() { }
			public void streamError(FunctionErrorException error) { }
		});

		providerEndpoint[0].send(new Payload("data"));
		check(callbackEntered.await(10, TimeUnit.SECONDS), "Data delivery callback was never entered");

		final CountDownLatch closed = new CountDownLatch(1);
		Thread closer = new Thread(new Runnable() {
			public void run() {
				endpoint.close();
				closed.countDown();
			}
		});
		closer.start();
		check(closed.await(5, TimeUnit.SECONDS), "close() blocked while a handler callback was running - the endpoint monitor was held during the callback");
		check(endpoint.isClosed(), "Endpoint should be closed");
		check(releaseCallback.getCount() == 1, "The callback should still have been blocked when close() completed");

		releaseCallback.countDown();
		closer.join(5000);
		check(dataCalls.get() == 1, "Expected exactly one data callback, got " + dataCalls.get());
	}

	//The provider closes the stream: the requestor's delivery task runs the streamClosed
	//callback (blocked here) while processing the STREAMEND. A send() from another thread
	//must complete - this was the connection-stream side of the Dec 9 deadlock.
	protected static void testRemoteEndCallbackDoesNotHoldLock(Firebus provider, Firebus requestor) throws Exception
	{
		final StreamEndpoint[] providerEndpoint = new StreamEndpoint[1];
		provider.registerStreamProvider("lock2", new StreamProvider() {
			public Payload acceptStream(Payload payload, StreamEndpoint streamEndpoint) {
				providerEndpoint[0] = streamEndpoint;
				return new Payload();
			}
			public StreamInformation getStreamInformation() { return null; }
			public int getStreamIdleTimeout() { return 10000; }
		}, 60);

		final CountDownLatch closeEntered = new CountDownLatch(1);
		final CountDownLatch releaseClose = new CountDownLatch(1);
		final AtomicInteger closeCalls = new AtomicInteger();
		StreamEndpoint endpoint = requestor.requestStream("lock2", new Payload(), 5000);
		endpoint.setHandler(new StreamHandler() {
			public void receiveStreamData(Payload p) { }
			public void streamClosed() {
				closeCalls.incrementAndGet();
				closeEntered.countDown();
				try { releaseClose.await(30, TimeUnit.SECONDS); } catch(InterruptedException e) { }
			}
			public void streamError(FunctionErrorException error) { }
		});

		providerEndpoint[0].close();
		check(closeEntered.await(10, TimeUnit.SECONDS), "streamClosed callback was never entered");

		final CountDownLatch sent = new CountDownLatch(1);
		Thread sender = new Thread(new Runnable() {
			public void run() {
				endpoint.send(new Payload("x"));
				sent.countDown();
			}
		});
		sender.start();
		check(sent.await(5, TimeUnit.SECONDS), "send() blocked while a streamClosed callback was running - the endpoint monitor was held during the callback");
		check(endpoint.isClosed(), "Endpoint should have been closed by the STREAMEND");

		releaseClose.countDown();
		sender.join(5000);
		check(closeCalls.get() == 1, "Expected exactly one streamClosed callback, got " + closeCalls.get());
	}

	//close() runs the streamClosed callback (blocked here) to completion on the calling
	//thread, but must not hold the monitor while doing so: a send() from another thread
	//has to complete. Before the fix, close() held the monitor through the callback.
	protected static void testLocalCloseCallbackDoesNotHoldLock(Firebus provider, Firebus requestor) throws Exception
	{
		final StreamEndpoint[] providerEndpoint = new StreamEndpoint[1];
		provider.registerStreamProvider("lock3", new StreamProvider() {
			public Payload acceptStream(Payload payload, StreamEndpoint streamEndpoint) {
				providerEndpoint[0] = streamEndpoint;
				return new Payload();
			}
			public StreamInformation getStreamInformation() { return null; }
			public int getStreamIdleTimeout() { return 10000; }
		}, 60);

		final CountDownLatch closeEntered = new CountDownLatch(1);
		final CountDownLatch releaseClose = new CountDownLatch(1);
		final AtomicInteger closeCalls = new AtomicInteger();
		StreamEndpoint endpoint = requestor.requestStream("lock3", new Payload(), 5000);
		endpoint.setHandler(new StreamHandler() {
			public void receiveStreamData(Payload p) { }
			public void streamClosed() {
				closeCalls.incrementAndGet();
				closeEntered.countDown();
				try { releaseClose.await(30, TimeUnit.SECONDS); } catch(InterruptedException e) { }
			}
			public void streamError(FunctionErrorException error) { }
		});

		final CountDownLatch closeReturned = new CountDownLatch(1);
		Thread closer = new Thread(new Runnable() {
			public void run() {
				endpoint.close();
				closeReturned.countDown();
			}
		});
		closer.start();
		check(closeEntered.await(10, TimeUnit.SECONDS), "streamClosed callback was never entered");

		final CountDownLatch sent = new CountDownLatch(1);
		Thread sender = new Thread(new Runnable() {
			public void run() {
				endpoint.send(new Payload("x"));
				sent.countDown();
			}
		});
		sender.start();
		check(sent.await(5, TimeUnit.SECONDS), "send() blocked while close() was running its streamClosed callback - the endpoint monitor was held during the callback");

		releaseClose.countDown();
		closer.join(5000);
		sender.join(5000);
		check(closeCalls.get() == 1, "Expected exactly one streamClosed callback, got " + closeCalls.get());
		check(closeReturned.getCount() == 0, "close() should have returned once the callback was released");
		check(endpoint.isClosed(), "Endpoint should be closed");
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