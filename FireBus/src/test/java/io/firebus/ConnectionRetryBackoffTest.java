package io.firebus;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.Cipher;
import javax.crypto.CipherInputStream;
import javax.crypto.CipherOutputStream;
import javax.crypto.SecretKey;
import javax.crypto.spec.IvParameterSpec;

import io.firebus.information.NodeAttemptInformation;
import io.firebus.information.NodeInformation;

//Verifies that a node which accepts connections and then immediately drops them
//(as seen in the connection dedup spin loop) is backed off with increasing delays
//and eventually given up on, instead of being retried in a tight loop.
public class ConnectionRetryBackoffTest
{
	protected static final String NETWORK = "firebustest_backoff";
	protected static final int DROPPER_NODE_ID = 777777;

	public static void main(String[] args) throws Exception
	{
		Firebus fb1 = null;
		DropperPeer peer = null;
		try
		{
			fb1 = new Firebus(0, NETWORK, "testpassword");
			ConnectionManager cm = fb1.nodeCore.getConnectionManager();

			//Fake peer that completes the handshake and then immediately drops the connection
			peer = new DropperPeer(NETWORK, cm.secretKey, DROPPER_NODE_ID);
			peer.start();

			NodeInformation dropper = fb1.nodeCore.getDirectory().getOrCreateNodeInformation(DROPPER_NODE_ID);
			dropper.addAddress(new Address("127.0.0.1", peer.getPort()));

			//Wait for the first attempt to be established and immediately dropped
			NodeAttemptInformation attempt = cm.getNodeAttempt(DROPPER_NODE_ID);
			long deadline = System.currentTimeMillis() + 15000;
			while(attempt.tries() < 1 && System.currentTimeMillis() < deadline)
				Thread.sleep(100);
			check(attempt.tries() >= 1, "An established-then-dropped connection should be recorded as a failed attempt");
			check(!attempt.isDueToTry(), "Should back off instead of retrying immediately");

			//While backed off, message-driven lookups should not force a new connection
			dropper.addAddress(new Address("127.0.0.1", peer.getPort())); //Simulate the address being re-discovered
			check(cm.getOrCreateConnectionForNode(DROPPER_NODE_ID) == null, "Should not create a connection while backed off");

			//Once the backoff window elapses a single further attempt should be made
			deadline = System.currentTimeMillis() + 15000;
			while(attempt.tries() < 2 && System.currentTimeMillis() < deadline)
				Thread.sleep(100);
			check(attempt.tries() >= 2, "Should retry once the backoff window has elapsed");

			//After repeated failures the node should be given up on entirely,
			//even while its address is present in the directory
			while(!attempt.isGivenUp())
				attempt.connectionFailed();
			check(attempt.isGivenUp(), "Should give up after repeated failures");
			dropper.addAddress(new Address("127.0.0.1", peer.getPort()));
			check(cm.getOrCreateConnectionForNode(DROPPER_NODE_ID) == null, "Should not create a connection to a given up node");
			int acceptsBefore = peer.getAcceptCount();
			Thread.sleep(2500);
			check(peer.getAcceptCount() == acceptsBefore, "Should stop attempting connections to a given up node");

			System.out.println("ConnectionRetryBackoffTest OK");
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
	//then holds the connection briefly and drops it.
	protected static class DropperPeer
	{
		protected final String networkName;
		protected final SecretKey secretKey;
		protected final int nodeId;
		protected ServerSocket server;
		protected Thread thread;
		protected AtomicInteger acceptCount = new AtomicInteger();
		protected volatile boolean quit;

		public DropperPeer(String networkName, SecretKey secretKey, int nodeId) throws IOException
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

				//Hold the connection briefly then drop it
				Thread.sleep(200);
			}
			catch(Exception e)
			{
				//The point of this peer is to drop connections, so ignore any errors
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