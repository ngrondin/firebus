package io.firebus;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.security.SecureRandom;

import javax.crypto.Cipher;
import javax.crypto.CipherInputStream;
import javax.crypto.CipherOutputStream;
import javax.crypto.SecretKey;
import javax.crypto.spec.IvParameterSpec;

//Verifies that a connection which completes the handshake but never carries any
//traffic in either direction is retired once Connection.NEVER_USED_LIMIT elapses.
//This is the receiver-side half of the dedup spin loop: a one-sided dead connection
//that never carried traffic is otherwise immune to every health rule and wins every
//dedup tie forever, so every fresh connection gets closed behind it.
public class ConnectionNeverUsedTest
{
	protected static final String NETWORK = "firebustest_neverused";
	protected static final int HOLDER_NODE_ID = 888888;

	public static void main(String[] args) throws Exception
	{
		long originalLimit = Connection.NEVER_USED_LIMIT;
		Connection.NEVER_USED_LIMIT = 3000;
		Firebus fb1 = null;
		HolderPeer peer = null;
		try
		{
			fb1 = new Firebus(0, NETWORK, "testpassword");
			ConnectionManager cm = fb1.nodeCore.getConnectionManager();

			//Fake peer that completes the handshake then holds the connection open, sending nothing
			peer = new HolderPeer(NETWORK, cm.secretKey, HOLDER_NODE_ID);
			peer.start();

			long created = System.currentTimeMillis();
			Connection conn = cm.createConnection(new Address("127.0.0.1", peer.getPort()));

			//Wait for the handshake to complete
			long deadline = created + 10000;
			while(!conn.isActive() && System.currentTimeMillis() < deadline)
				Thread.sleep(50);
			check(conn.isActive(), "Connection should establish with the peer, state: " + conn.getStateAsString());

			//While within the never-used window the connection must be considered healthy
			check(conn.isHealthy(), "A freshly established connection should be healthy before the never-used limit");

			//Wait past the never-used limit (measured from connection creation) plus a margin
			//larger than the 500ms maintenance interval so the health check has time to act
			long target = created + Connection.NEVER_USED_LIMIT + 800;
			while(System.currentTimeMillis() < target)
				Thread.sleep(50);
			check(!conn.isHealthy(), "A connection that never carried traffic should be unhealthy after " + Connection.NEVER_USED_LIMIT + "ms");

			//The maintenance loop should close it, removing it from the manager
			deadline = System.currentTimeMillis() + 5000;
			while(!(conn.isClosing() || conn.isDead()) && System.currentTimeMillis() < deadline)
				Thread.sleep(100);
			check(conn.isClosing() || conn.isDead(),
				"Never-used connection should be closed by the health check, state: " + conn.getStateAsString());

			System.out.println("ConnectionNeverUsedTest OK (state: " + conn.getStateAsString() + ")");
		}
		finally
		{
			Connection.NEVER_USED_LIMIT = originalLimit;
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
	//then holds the connection open without sending any traffic.
	protected static class HolderPeer
	{
		protected final String networkName;
		protected final SecretKey secretKey;
		protected final int nodeId;
		protected ServerSocket server;
		protected Thread thread;
		protected volatile boolean quit;

		public HolderPeer(String networkName, SecretKey secretKey, int nodeId) throws IOException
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

				//Hold the connection open without sending any traffic until told to stop
				while(!quit)
					Thread.sleep(200);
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