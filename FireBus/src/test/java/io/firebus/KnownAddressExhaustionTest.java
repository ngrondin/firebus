package io.firebus;

import io.firebus.information.KnownAddressInformation;

//Verifies that a known address whose connections are established but immediately
//dropped accumulates failures instead of being reset on every successful handshake.
//In the production incident the DNS-discovery path kept re-dialing an unreachable
//node forever: each fresh handshake reset the known-address failure counter, so
//the address was never exhausted and dialing never stopped, even though the node
//attempt tracker had given up. Success should now only be recorded when a
//connection actually survives its establishment, so repeated instant deaths
//eventually exhaust the address and dialing goes quiet.
public class KnownAddressExhaustionTest
{
	protected static final String NETWORK = "firebustest_kaiexhaustion";
	protected static final int DROPPER_NODE_ID = 666666;

	public static void main(String[] args) throws Exception
	{
		Firebus fb1 = null;
		ConnectionRetryBackoffTest.DropperPeer peer = null;
		try
		{
			fb1 = new Firebus(0, NETWORK, "testpassword");
			ConnectionManager cm = fb1.nodeCore.getConnectionManager();
			cm.minimumConnectedNodeCount = 0; //Isolate the known-address dial path

			//Fake peer that completes the handshake and then immediately drops the connection
			peer = new ConnectionRetryBackoffTest.DropperPeer(NETWORK, cm.secretKey, DROPPER_NODE_ID);
			peer.start();

			cm.addKnownNodeAddress("127.0.0.1", peer.getPort());
			check(cm.knownAddresses.size() == 1, "Test setup should have exactly one known address");
			KnownAddressInformation kai = cm.knownAddresses.get(0);

			//The first established-then-dropped connection must count as a failure
			//and put the address into backoff instead of retrying immediately
			long deadline = System.currentTimeMillis() + 15000;
			while(System.currentTimeMillis() < deadline)
			{
				if(kai.tries() >= 1 && !kai.isDueToTry())
					break;
				Thread.sleep(100);
			}
			check(kai.tries() >= 1, "An established-then-dropped connection should count as a known address failure");
			check(!kai.isDueToTry(), "The known address should back off after a failure instead of being retried immediately");

			//Repeated instant deaths must accumulate: the address should eventually
			//be exhausted and removed, which is what finally stops the dialing
			deadline = System.currentTimeMillis() + 60000;
			while(!cm.knownAddresses.isEmpty() && System.currentTimeMillis() < deadline)
				Thread.sleep(200);
			check(cm.knownAddresses.isEmpty(),
				"A known address should be removed after repeated instant-death failures");

			//Once removed, no further connection attempts should be made
			int acceptsBefore = peer.getAcceptCount();
			Thread.sleep(2500);
			check(peer.getAcceptCount() == acceptsBefore,
				"Connection attempts should stop once the address has been removed");

			System.out.println("KnownAddressExhaustionTest OK (attempts: " + peer.getAcceptCount() + ")");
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
}
