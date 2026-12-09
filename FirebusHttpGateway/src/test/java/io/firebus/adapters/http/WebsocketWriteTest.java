package io.firebus.adapters.http;

import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import javax.servlet.http.WebConnection;

//Verifies that websocket writes never block the calling thread. During the Dec 9 incident a
//browser that died mid-stream left a firebus stream pool delivery task blocked forever inside
//send()'s os.write(): the TCP connection was a black hole (no FIN, no error), the write could
//not be interrupted, and the pool starved until the node was rebooted. send() now only
//enqueues a finished frame; a dedicated per-connection writer thread does the blocking write,
//and a full queue drops the connection instead of blocking the caller.
public class WebsocketWriteTest
{
	public static void main(String[] args) throws Exception
	{
		testFrameOrderingAndFraming();
		testSendDoesNotBlockOnDeadSocket();
		testOverflowDropsConnection();
		System.out.println("WebsocketWriteTest OK (websocket writes are asynchronous and bounded)");
	}

	//Frames must reach the socket in order, with correct websocket framing for 7-bit,
	//16-bit length and binary opcodes.
	protected static void testFrameOrderingAndFraming() throws Exception
	{
		RecordingOutputStream out = new RecordingOutputStream();
		TestWebsocketConnection handler = new TestWebsocketConnection();
		handler.init(fakeConnection(new QuietInputStream(), out));
		try {
			handler.sendStringMessage("abc");
			char[] chars = new char[200];
			for(int i = 0; i < chars.length; i++) chars[i] = 'x';
			handler.sendStringMessage(new String(chars));
			handler.sendBinaryMessage(new byte[] {1, 2, 3});

			long deadline = System.currentTimeMillis() + 5000;
			while(out.written.size() < 3 && System.currentTimeMillis() < deadline)
				Thread.sleep(50);
			check(out.written.size() == 3, "Expected 3 frames to be written, got " + out.written.size());

			byte[] f0 = out.written.get(0);
			check(f0.length == 5 && (f0[0] & 0xff) == 0x81 && (f0[1] & 0xff) == 3
					&& f0[2] == 'a' && f0[3] == 'b' && f0[4] == 'c', "7-bit text frame framing is wrong");
			byte[] f1 = out.written.get(1);
			check(f1.length == 204 && (f1[0] & 0xff) == 0x81 && (f1[1] & 0xff) == 126
					&& (f1[2] & 0xff) == 0 && (f1[3] & 0xff) == 200, "16-bit length frame framing is wrong");
			byte[] f2 = out.written.get(2);
			check(f2.length == 5 && (f2[0] & 0xff) == 0x82 && (f2[1] & 0xff) == 3
					&& f2[2] == 1 && f2[3] == 2 && f2[4] == 3, "Binary frame framing is wrong");
		} finally {
			handler.destroy();
		}
	}

	//The socket write blocks forever (half-dead browser). send() must still return: the
	//frame is handed to the writer thread's queue, not written on the calling thread.
	protected static void testSendDoesNotBlockOnDeadSocket() throws Exception
	{
		final BlockingOutputStream out = new BlockingOutputStream();
		final TestWebsocketConnection handler = new TestWebsocketConnection();
		handler.init(fakeConnection(new QuietInputStream(), out));
		try {
			final CountDownLatch sent = new CountDownLatch(1);
			Thread sender = new Thread(new Runnable() {
				public void run() {
					handler.sendStringMessage("hello");
					sent.countDown();
				}
			});
			sender.start();
			check(sent.await(3, TimeUnit.SECONDS), "sendStringMessage blocked on a dead socket - writes must be asynchronous");
			sender.join(5000);
		} finally {
			handler.destroy(); // closes the output stream, which unblocks the writer thread
		}
	}

	//The writer thread takes the first frame and blocks; the queue then fills to capacity.
	//The next send must drop the connection (onClose) instead of blocking the caller.
	protected static void testOverflowDropsConnection() throws Exception
	{
		BlockingOutputStream out = new BlockingOutputStream();
		TestWebsocketConnection handler = new TestWebsocketConnection();
		handler.init(fakeConnection(new QuietInputStream(), out));
		try {
			int sends = 0;
			while(handler.closedLatch.getCount() > 0 && sends < 500) {
				long start = System.currentTimeMillis();
				handler.sendStringMessage("frame" + sends);
				check(System.currentTimeMillis() - start < 1000, "send() blocked while the write queue was filling");
				sends++;
			}
			check(handler.closedLatch.getCount() == 0, "Connection was not dropped when the write queue overflowed");
			check(sends <= 100, "Overflow took too many sends (" + sends + "), queue capacity may not be applied");
		} finally {
			handler.destroy();
		}
	}

	protected static class TestWebsocketConnection extends WebsocketConnectionHandler {
		final CountDownLatch closedLatch = new CountDownLatch(1);
		protected void onOpen() { }
		protected void onStringMessage(String msg) { }
		protected void onBinaryMessage(byte[] msg) { }
		protected void onClose() { closedLatch.countDown(); }
	}

	protected static class RecordingOutputStream extends javax.servlet.ServletOutputStream {
		final List<byte[]> written = Collections.synchronizedList(new ArrayList<byte[]>());
		public void write(byte[] b, int off, int len) {
			byte[] copy = new byte[len];
			System.arraycopy(b, off, copy, 0, len);
			written.add(copy);
		}
		public void write(int b) {
			write(new byte[] {(byte)b}, 0, 1);
		}
		public boolean isReady() { return true; }
		public void setWriteListener(javax.servlet.WriteListener listener) { }
		public void flush() { }
		public void close() { }
	}

	protected static class BlockingOutputStream extends javax.servlet.ServletOutputStream {
		final CountDownLatch release = new CountDownLatch(1);
		volatile boolean closed = false;
		public void write(byte[] b, int off, int len) throws java.io.IOException {
			try { release.await(60, TimeUnit.SECONDS); } catch(InterruptedException e) { }
			if(closed) throw new java.io.IOException("stream closed");
		}
		public void write(int b) throws java.io.IOException {
			write(new byte[] {(byte)b}, 0, 1);
		}
		public boolean isReady() { return !closed; }
		public void setWriteListener(javax.servlet.WriteListener listener) { }
		public void flush() { }
		public void close() {
			closed = true;
			release.countDown();
		}
	}

	protected static class QuietInputStream extends javax.servlet.ServletInputStream {
		volatile boolean closed = false;
		public int read() {
			while(!closed) {
				try { Thread.sleep(100); } catch(InterruptedException e) { }
			}
			return -1;
		}
		public boolean isFinished() { return closed; }
		public boolean isReady() { return !closed; }
		public void setReadListener(javax.servlet.ReadListener listener) { }
		public void close() { closed = true; }
	}

	protected static WebConnection fakeConnection(final InputStream in, final OutputStream out) {
		return (WebConnection) Proxy.newProxyInstance(WebsocketWriteTest.class.getClassLoader(),
				new Class[] { WebConnection.class }, new InvocationHandler() {
			public Object invoke(Object proxy, Method method, Object[] args) {
				String name = method.getName();
				if(name.equals("getInputStream")) return in;
				if(name.equals("getOutputStream")) return out;
				if(method.getReturnType() == boolean.class) return Boolean.FALSE;
				if(method.getReturnType() == int.class) return Integer.valueOf(0);
				if(method.getReturnType() == long.class) return Long.valueOf(0);
				return null;
			}
		});
	}

	protected static void check(boolean condition, String message)
	{
		if(!condition)
			throw new AssertionError(message);
	}
}