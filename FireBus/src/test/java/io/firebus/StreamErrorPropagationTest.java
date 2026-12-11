package io.firebus;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import io.firebus.exceptions.FunctionErrorException;
import io.firebus.information.StreamInformation;
import io.firebus.interfaces.StreamProvider;
import io.firebus.utils.StreamReceiver;
import io.firebus.utils.StreamSender;

//Verifies that a provider-side stream failure reaches the receiver with its real cause,
//instead of being masked by "Stream Receiver connection closed before completion". This is
//the failure mode of the dataload incident: the S3 stream adapter failed (or died) while
//streaming a file, and the receiver only saw the generic masking message because
//StreamReceiver.streamClosed() overwrote the recorded error when the stream was closed,
//and StreamSender.receiveStreamData() swallowed mid-stream read failures silently.
//
//Scenario 1 mimics S3StreamAdapter's GetObject failing on its executor thread after the
//stream was accepted: the receiver must see the real S3 error.
//Scenario 2 mimics an S3 read dying in the middle of a transfer: the sender must report
//the failure to the peer and to its completion listener, and the receiver must see the
//real cause instead of waiting for an idle-timeout close.
public class StreamErrorPropagationTest
{
	protected static final String NETWORK = "firebustest_errorpropagation";
	protected static final int IDLE_TIMEOUT = 3000;

	public static void main(String[] args) throws Exception
	{
		Firebus provider = new Firebus(0, NETWORK, "testpassword");
		Firebus requestor = null;
		try
		{
			provider.registerStreamProvider("failafteraccept", new StreamProvider() {
				public Payload acceptStream(Payload payload, final StreamEndpoint streamEndpoint) throws FunctionErrorException {
					//Accept immediately, like S3StreamAdapter does, then fail asynchronously
					//when the S3 call fails on its executor thread
					new Thread(new Runnable() {
						public void run() {
							try { Thread.sleep(200); } catch(Exception e) { }
							streamEndpoint.error(new FunctionErrorException("Error calling S3 service", new RuntimeException("AccessDenied"), 403));
						}
					}).start();
					return null;
				}
				public StreamInformation getStreamInformation() { return null; }
				public int getStreamIdleTimeout() { return IDLE_TIMEOUT; }
			}, 60);

			final AtomicReference<Throwable> sendFailure = new AtomicReference<Throwable>();
			final CountDownLatch failureReported = new CountDownLatch(1);
			provider.registerStreamProvider("failmidstream", new StreamProvider() {
				public Payload acceptStream(Payload payload, StreamEndpoint streamEndpoint) throws FunctionErrorException {
					try {
						new StreamSender(new FailingInputStream(100), streamEndpoint, new StreamSender.CompletionListener() {
							public void completed(byte[] bytes) { }
							public void error(Throwable error) {
								sendFailure.set(error);
								failureReported.countDown();
							}
						});
					} catch(IOException e) {
						throw new FunctionErrorException("Could not start stream", e);
					}
					return null;
				}
				public StreamInformation getStreamInformation() { return null; }
				public int getStreamIdleTimeout() { return IDLE_TIMEOUT; }
			}, 60);

			requestor = new Firebus(0, NETWORK, "testpassword");
			requestor.addKnownNodeAddress("127.0.0.1", provider.nodeCore.getConnectionManager().getPort());
			waitForConnection(requestor, provider.nodeCore.getNodeId());
			Thread.sleep(500); //Let any connection-time correlation traffic settle

			//Scenario 1: the receiver must see the real error, not the masking message
			StreamEndpoint sep = requestor.requestStream("failafteraccept", new Payload("get file1"), 5000);
			String failure = syncError(new StreamReceiver(new ByteArrayOutputStream(), sep));
			check(failure != null && failure.contains("Error calling S3 service"),
				"Scenario 1: expected the real S3 error to reach the receiver, got: " + failure);
			check(failure != null && !failure.contains("closed before completion"),
				"Scenario 1: the masking message should not be reported, got: " + failure);

			//Scenario 2: the mid-stream failure must reach the receiver with its cause, the
			//provider's completion listener must be notified (that is what logs it), and the
			//first chunk must have been delivered before the failure
			sep = requestor.requestStream("failmidstream", new Payload("get file2"), 5000);
			ByteArrayOutputStream baos = new ByteArrayOutputStream();
			String midFailure = syncError(new StreamReceiver(baos, sep));
			check(midFailure != null && midFailure.contains("Error sending stream data"),
				"Scenario 2: expected the mid-stream failure to reach the receiver, got: " + midFailure);
			check(midFailure != null && !midFailure.contains("closed before completion"),
				"Scenario 2: the masking message should not be reported, got: " + midFailure);
			check(baos.size() == 100, "Scenario 2: expected the first chunk to be delivered before the failure, got " + baos.size() + " bytes");
			check(failureReported.await(5, TimeUnit.SECONDS),
				"Scenario 2: the sender's completion listener should have been notified of the failure");
			Throwable reported = sendFailure.get();
			check(reported instanceof FunctionErrorException
					&& reported.getCause() instanceof IOException
					&& "S3 read failed".equals(reported.getCause().getMessage()),
				"Scenario 2: expected the original IOException as the cause, got: " + reported);

			System.out.println("StreamErrorPropagationTest OK");
		}
		finally
		{
			if(requestor != null) requestor.close();
			provider.close();
		}
	}

	//Runs the receiver to completion and returns the error message sync() threw, or null if it completed
	protected static String syncError(StreamReceiver receiver) {
		try {
			receiver.sync();
			return null;
		} catch(FunctionErrorException e) {
			return e.getMessage();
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

	//An input stream that delivers the first chunk, then dies like a dropped S3 connection
	protected static class FailingInputStream extends InputStream {
		protected final int failAfter;
		protected int sent;

		protected FailingInputStream(int failAfter) {
			this.failAfter = failAfter;
		}

		public int read() throws IOException {
			throw new IOException("S3 read failed");
		}

		public int read(byte[] b, int off, int len) throws IOException {
			if(sent >= failAfter)
				throw new IOException("S3 read failed");
			int n = Math.min(len, failAfter - sent);
			for(int i = 0; i < n; i++)
				b[off + i] = (byte)(sent + i);
			sent += n;
			return n;
		}
	}
}