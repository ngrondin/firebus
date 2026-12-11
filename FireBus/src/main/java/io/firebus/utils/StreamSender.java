package io.firebus.utils;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

import io.firebus.Payload;
import io.firebus.StreamEndpoint;
import io.firebus.exceptions.FunctionErrorException;
import io.firebus.interfaces.StreamHandler;

public class StreamSender implements StreamHandler {
	
	public interface CompletionListener {
		public void completed(byte[] bytes);
		public void error(Throwable error);
	}
	
	protected InputStream inputStream;
	protected StreamEndpoint streamEndpoint;
	protected CompletionListener listener;
	protected int chunkSequence;
	protected byte[] chunkBytes;
	protected int chunkLength;
	protected long bytesSent;
	protected boolean completed;
	protected long start;
	protected long lastLoggedProgress;
	protected FunctionErrorException error;
	protected boolean waiting;
	protected byte[] completionBytes;
	
	public StreamSender(InputStream is, StreamEndpoint sep, CompletionListener l) throws IOException {
		inputStream = is;
		streamEndpoint = sep;
		listener = l;
		init();
	}

	public StreamSender(InputStream is, StreamEndpoint sep) throws IOException {
		inputStream = is;
		streamEndpoint = sep;
		init();
	}

	
	protected void init() throws IOException {
		chunkSequence = -1;
		chunkBytes = new byte[16384];
		chunkLength = 0;
		bytesSent = 0;
		completed = false;
		waiting = false;
		error = null;
		start = System.currentTimeMillis();
		lastLoggedProgress = start;
		streamEndpoint.setHandler(this);
		sendNextChunk();		
	}
	
	
	protected void sendNextChunk() throws IOException {
		chunkSequence++;
		chunkLength = inputStream.read(chunkBytes);
		if(chunkLength > -1) {
			sendChunk();
		} else {
			completed = true;
			Payload chunk = new Payload(new byte[0]);
			chunk.metadata.put("ctl", "complete");
			streamEndpoint.send(chunk);
		}
	}
	
	protected void sendChunk() {
		Payload chunk = new Payload(chunkLength == chunkBytes.length ? chunkBytes : Arrays.copyOf(chunkBytes, chunkLength));
		chunk.metadata.put("ctl", "chunk");
		chunk.metadata.put("seq", "" + chunkSequence);
		streamEndpoint.send(chunk);
	}
	
	public void receiveStreamData(Payload payload) {
		try {
			String ctl = payload.metadata.get("ctl");
			if(ctl.equals("next")) {
				bytesSent += chunkLength;
				sendNextChunk();
			} else if(ctl.equals("complete")) {
				complete(payload.getBytes());
			} else if(ctl.equals("resend")) {
				sendChunk();
			} else if(ctl.equals("fail")) {
				fail(payload.metadata.get("error"));
			}
		} catch(Exception e) {
			fail("Error sending stream data: " + (e.getMessage() != null ? e.getMessage() : e.toString()), e);
		}
	}
	
	public void streamClosed() {
		if(completed == false) {
			if(error == null)
				fail("Stream Sender Connection closed before completion");
			else
				close();
		}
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
		streamEndpoint.setHandler(null);
		streamEndpoint.error(err); //Tell the peer the real cause, instead of letting it discover a bare close
		close();
	}
	
	protected void processError(FunctionErrorException e) {
		error = e;
		if(listener != null) 
			listener.error(e);	
	}
	
	protected void complete(byte[] bytes) {
		completionBytes = bytes;
		if(listener != null) 
			listener.completed(bytes);
		close();
	}
	
	private void close() {
		try {
			inputStream.close();
			streamEndpoint.close();
			synchronized(this) {
				this.notify();
			}
		} catch(Exception e) { }
	}

	public byte[] sync() throws FunctionErrorException {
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
		return completionBytes;
	}
	
	public long getBytesSent() {
		return bytesSent;
	}


}
