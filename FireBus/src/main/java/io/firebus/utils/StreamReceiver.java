package io.firebus.utils;

import java.io.OutputStream;
import java.util.Timer;
import java.util.TimerTask;

import io.firebus.Payload;
import io.firebus.StreamEndpoint;
import io.firebus.exceptions.FunctionErrorException;
import io.firebus.interfaces.StreamHandler;

/**
 * Receives a stream into an output stream or a chunk listener.
 * - "chunk": written, then "next" is asked for
 * - "complete": the completion listener runs on its own thread, not on the stream thread: it can take long
 *   (e.g. storing a big received file elsewhere) and stream threads are interrupted after the firebus timeout.
 *   While it runs, a "wait" control (with "progress" when the listener knows it) goes to the peer every few seconds, so neither side's idle timeout closes the stream.
 */
public class StreamReceiver implements StreamHandler {
	protected static final long KEEPALIVE_MS = 2000;
	protected static final Timer keepAliveTimer = new Timer("fbStreamKeepAlive", true);

	public interface CompletionListener {
		public byte[] completed() throws Exception;
		public void error(Throwable error);
		/** How far completed() has got, 0-100, sent with each "wait"; -1 = not known */
		public default int progress() { return -1; }
	}
	
	public interface ChunkListener {
		public void chunk(byte[] bytes);
		public byte[] completed() throws Exception;
		public void error(Throwable error);
	}
	
	protected OutputStream outputStream;
	protected StreamEndpoint streamEndpoint;
	protected CompletionListener compListener;
	protected ChunkListener chunkListener;
	protected long bytesReceived;
	protected long start;
	protected int chunkSequence;
	protected boolean complete;
	protected long lastLoggedProgress;
	protected boolean waiting;
	protected FunctionErrorException error;
	
	public StreamReceiver(OutputStream os, StreamEndpoint sep) {
		outputStream = os;
		streamEndpoint = sep;
		init();
	}
	
	public StreamReceiver(OutputStream os, StreamEndpoint sep, CompletionListener l) {
		outputStream = os;
		streamEndpoint = sep;
		compListener = l;
		init();
	}
	
	public StreamReceiver(StreamEndpoint sep, ChunkListener l) {
		streamEndpoint = sep;
		chunkListener = l;
		init();
	}
	
	private void init() {
		bytesReceived = 0;
		chunkSequence = 0;
		complete = false;
		waiting = false;
		error = null;
		start = System.currentTimeMillis();
		lastLoggedProgress = start;
		streamEndpoint.setHandler(this);		
	}
	
	public void receiveStreamData(Payload payload) {
		try {
			byte[] bytes = payload.getBytes();
			String ctl = payload.metadata.get("ctl");
			if(ctl.equals("chunk")) {
				if(payload.metadata.containsKey("seq")) {
					int seq = Integer.parseInt(payload.metadata.get("seq"));
					if(seq == chunkSequence) {
						bytesReceived += bytes.length;
						if(outputStream != null) {
							outputStream.write(bytes);	
							outputStream.flush();
						} else if(chunkListener != null) {
							chunkListener.chunk(bytes);
						}
						chunkSequence++;
						Payload resp = new Payload();
						resp.metadata.put("ctl", "next");
						streamEndpoint.send(resp);
						long now = System.currentTimeMillis();
						if(lastLoggedProgress < now - 10000) {
							lastLoggedProgress = now;
						}
					} else {
						fail("Chunk out of sequence");
					}
				} else {
					fail("Missing sequence number");
				}
			} else if(ctl.equals("complete")) {
				completeInBackground();
			}
		} catch(Exception e) {
			fail(e.getMessage() != null ? e.getMessage() : e.toString(), e);
		}		
	}

	public void streamClosed() {
		if(complete == false && error == null)
			fail("Stream Receiver connection closed before completion");	
		else
			close();
	}
	
	public void streamError(FunctionErrorException error) {
		processError(error);
		close();
	}
	
	protected void fail(String message) {
		fail(message, null);
	}
	
	protected void fail(String message, Throwable cause) {
		if(error != null) { //Already failed: keep the first recorded cause
			close();
			return;
		}
		FunctionErrorException err = new FunctionErrorException(message, cause);
		processError(err); //Record before notifying the peer, so the close callback triggered by the notification can't overwrite it
		streamEndpoint.error(err);
		close();
	}
	
	protected void processError(FunctionErrorException err) {
		error = err;
		if(compListener != null)
			compListener.error(error);
		else if(chunkListener != null)
			chunkListener.error(error);
	}
	
	protected void completeInBackground() {
		TimerTask keepAlive = new TimerTask() {
			public void run() {
				Payload wait = new Payload();
				wait.metadata.put("ctl", "wait");
				int progress = compListener != null ? compListener.progress() : -1;
				if(progress > -1)
					wait.metadata.put("progress", String.valueOf(progress));
				streamEndpoint.send(wait);
				streamEndpoint.keepAlive();
			}
		};
		keepAliveTimer.schedule(keepAlive, KEEPALIVE_MS, KEEPALIVE_MS);
		Thread worker = new Thread(new Runnable() {
			public void run() {
				try {
					byte[] completionbytes = complete();
					keepAlive.cancel();
					Payload resp = new Payload(completionbytes);
					resp.metadata.put("ctl", "complete");
					complete = true;
					streamEndpoint.send(resp);
				} catch(Exception e) {
					keepAlive.cancel();
					fail(e.getMessage() != null ? e.getMessage() : e.toString(), e);
				}
			}
		}, "fbStreamComplete");
		worker.setDaemon(true);
		worker.start();
	}
	
	protected byte[] complete() throws Exception {
		if(compListener != null)
			return compListener.completed();
		else if(chunkListener != null)
			return chunkListener.completed();
		return null;
	}
	
	private void close() {
		try {
			outputStream.flush();
			outputStream.close();
			streamEndpoint.close();
			synchronized(this) {
				this.notify();
			}
		} catch(Exception e) { }
	}

	public void sync() throws FunctionErrorException {
		try {
			waiting = true;
			synchronized(this) {
				this.wait();
			}
			waiting = false;
		} catch(Exception e) {
			throw new FunctionErrorException("Error waiting for stream to complete", e);
		}
		if(error != null)
			throw error;
	}
	
	public long getBytesReceived() {
		return bytesReceived;
	}

}
