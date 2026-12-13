package io.firebus;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.Cipher;
import javax.crypto.CipherInputStream;
import javax.crypto.CipherOutputStream;
import javax.crypto.SecretKey;
import javax.crypto.spec.IvParameterSpec;

//Verifies that closing a connection removes it from the manager and terminates its
//listen thread, even on runtimes where socket.close() does not interrupt a blocked
//read. The production incident was a connection whose thread stayed parked in
//is.read() on a closed socket forever: the stale object was never removed from the
//manager, won every dedup tie, and every fresh connection got closed behind it.
//The bounded read timeout (Connection.READ_TIMEOUT) guarantees the thread wakes up
//within a second, sees the connection is no longer active, and removes itself.
public class ClosedConnectionRemovalTest
{
	protected static final String NETWORK = "firebustest_closedremoval";
	protected static final int HOLDER_NODE_ID = 999999;

	public static void main(String[] args) throws Exception
	{
		Firebus fb1 = null;
		CountingHolderPeer peer = null;
		try
		{
			fb1 = new Firebus(0, NETWORK, "testpassword");
			ConnectionManager cm = fb1.nodeCore.getConnectionManager();

			//Fake peer that completes the handshake then holds the connection open
			peer = new CountingHolderPeer(NETWORK, cm.secretKey, HOLDER_NODE_ID);
			peer.start();

			Connection c1 = cm.createConnection(new Address("127.0.0.1", peer.getPort()));
			long deadline = System.currentTimeMillis() + 10000;
			while(!c1.isActive() && System.currentTimeMillis() < deadline)
				Thread.sleep(50);
			check(c1.isActive(), "Connection should establish with the peer, state: " + c1.getStateAsString());
			check(c1.socket.getSoTimeout() == Connection.READ_TIMEOUT,
				"Reads on an established connection should be bounded so a blocked thread always wakes up");

			//Simulate the maintenance loop closing the connection (health rule or dedup)
			c1.close();
			check(c1.isClosing(), "close() should move the connection to the closing state");

			//The listen thread must wake up, run connectionClosed, and remove itself
			//from the manager instead of lingering forever as a zombie
			deadline = System.currentTimeMillis() + 5000;
			while((cm.connections.contains(c1) || c1.isAlive()) && System.currentTimeMillis() < deadline)
				Thread.sleep(50);
			check(!cm.connections.contains(c1),
				"A closed connection should be removed from the manager instead of lingering as a zombie");
			check(!c1.isAlive(), "The listen thread of a closed connection should terminate");

			//A fresh connection to the same peer must not be closed behind the removed one
			Connection c2 = cm.createConnection(new Address("127.0.0.1", peer.getPort()));
			deadline = System.currentTimeMillis() + 10000;
			while(!c2.isActive() && System.currentTimeMillis() < deadline)
				Thread.sleep(50);
			check(c2.isActive(), "Fresh connection should establish, state: " + c2.getStateAsString());
			check(peer.getAcceptCount() == 2, "Both connections should have been accepted by the peer");

			//Let several maintenance cycles pass; dedup must keep the fresh connection alive
			Thread.sleep(2000);
			check(cm.connections.contains(c2),
				"A fresh connection should survive dedup now that the closed one is gone");
			check(c2.isActive(), "Fresh connection should still be active after maintenance cycles, state: " + c2.getStateAsString());

			System.out.println("ClosedConnectionRemovalTest OK");
		}
		finally
		{
			if(peer != null) peer.close();
			if(fb1 != null) fb1.close();
		}
	}

	protected static void check(boolean condition, String message)
	{
		if(!condition)
			throw new AssertionError(message);
	}

	//Speaks just enough of the firebus handshake to be recognised as a node,
	//then holds each connection open until the firebus side closes it.
	protected static class CountingHolderPeer
	{
		protected final String networkName;
		protected final SecretKey secretKey;
		protected final int nodeId;
		protected ServerSocket server;
		protected Thread thread;
		protected AtomicInteger acceptCount = new AtomicInteger();
		protected volatile boolean quit;

		public CountingHolderPeer(String networkName, SecretKey secretKey, int nodeId) throws IOException
		{
			this.networkName = networkName;
			this.secretKey = secretKey;
			this.nodeId = nodeId;
			server = new ServerSocket(0);
		}

		public int getPort()
		{
			return server.getLocalPort();
		}

		public int getAcceptCount()
		{
			return acceptCount.get();
		}

		public void start()
		{
			thread = new Thread(new Runnable() {
				public void run()
				{
					try
					{
						while(!quit)
						{
							Socket socket = server.accept();
							acceptCount.incrementAndGet();
							handle(socket);
						}
					}
					catch(Exception e)
					{
						//Server closed - done
					}
				}
			});
			thread.setDaemon(true);
			thread.start();
		}

		public void close()
		{
			quit = true;
			try
			{
				server.close();
			}
			catch(Exception e) {}
		}

		protected void handle(Socket socket)
		{
			try
			{
				InputStream is = socket.getInputStream();
				OutputStream os = socket.getOutputStream();

				int nameLen = is.read();
				byte[] nameBytes = new byte[nameLen];
				readFully(is, nameBytes);

				byte[] name = networkName.getBytes();
				os.write(name.length);
				os.write(name);
				os.flush();

				byte[] serverIV = new byte[16];
				new SecureRandom().nextBytes(serverIV);
				os.write(serverIV);
				os.flush();
				byte[] clientIV = new byte[16];
				readFully(is, clientIV);

				Cipher enc = Cipher.getInstance("AES/CFB8/NoPadding");
				enc.init(Cipher.ENCRYPT_MODE, secretKey, new IvParameterSpec(serverIV));
				Cipher dec = Cipher.getInstance("AES/CFB8/NoPadding");
				dec.init(Cipher.DECRYPT_MODE, secretKey, new IvParameterSpec(clientIV));
				CipherInputStream cis = new CipherInputStream(is, dec);
				CipherOutputStream cos = new CipherOutputStream(os, enc);

				byte[] remoteCheck = new byte[4];
				readFully(cis, remoteCheck);
				byte[] checkBytes = {(byte)0xCA, (byte)0xFE, (byte)0xBA, (byte)0xBE};
				cos.write(checkBytes);
				cos.flush();

				byte[] ab = new byte[4];
				readFully(cis, ab); //Client node id
				readFully(cis, ab); //Client address
				readFully(cis, ab); //Client port
				cos.write(ByteBuffer.allocate(4).putInt(nodeId).array());
				cos.write(InetAddress.getByName("127.0.0.1").getAddress());
				cos.write(ByteBuffer.allocate(4).putInt(server.getLocalPort()).array());
				cos.flush();

				//Hold the connection open, but notice when the firebus side closes it
				//so the next connection can be accepted
				socket.setSoTimeout(200);
				while(!quit)
				{
					try
					{
						if(is.read() < 0)
							break; //The firebus side closed the connection
					}
					catch(SocketTimeoutException e)
					{
						//Nothing to read - keep holding
					}
				}
			}
			catch(Exception e)
			{
				//The point of this peer is to hold connections, so ignore any errors
			}
			finally
			{
				try
				{
					socket.close();
				}
				catch(Exception e) {}
			}
		}

		protected static void readFully(InputStream is, byte[] buf) throws IOException
		{
			int pos = 0;
			while(pos < buf.length)
			{
				int r = is.read(buf, pos, buf.length - pos);
				if(r < 0)
					throw new IOException("Stream closed");
				pos += r;
			}
		}
	}
}
