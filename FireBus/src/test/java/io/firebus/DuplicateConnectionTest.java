package io.firebus;

//Verifies that when two connections exist to the same remote node,
//the duplicate (lowest traffic) is closed by the connection maintenance loop.
public class DuplicateConnectionTest
{
	protected static final String NETWORK = "firebustest_dedup";

	public static void main(String[] args) throws Exception
	{
		Firebus fb2 = new Firebus(0, NETWORK, "testpassword");
		Firebus fb1 = null;
		try
		{
			fb1 = new Firebus(0, NETWORK, "testpassword");
			fb1.addKnownNodeAddress("127.0.0.1", fb2.nodeCore.getConnectionManager().getPort());

			ConnectionManager cm1 = fb1.nodeCore.getConnectionManager();
			long deadline = System.currentTimeMillis() + 15000;
			while(!cm1.hasConnectionForNode(fb2.nodeCore.getNodeId()) && System.currentTimeMillis() < deadline)
				Thread.sleep(200);
			check(cm1.hasConnectionForNode(fb2.nodeCore.getNodeId()), "No connection to node 2");

			//Create a duplicate connection to the same node
			Connection duplicate = new Connection(
				new Address("127.0.0.1", fb2.nodeCore.getConnectionManager().getPort()),
				fb1.nodeCore.getNetworkName(),
				cm1.secretKey,
				cm1.nodeId,
				cm1.getPort(),
				cm1);

			//Wait for the maintenance loop to close the duplicate
			deadline = System.currentTimeMillis() + 15000;
			while(!(duplicate.isClosing() || duplicate.isDead()) && System.currentTimeMillis() < deadline)
				Thread.sleep(200);

			check(duplicate.isClosing() || duplicate.isDead(), "Duplicate connection should have been closed");

			System.out.println("DuplicateConnectionTest OK");
		}
		finally
		{
			if(fb1 != null) fb1.close();
			fb2.close();
		}
	}

	protected static void check(boolean condition, String message)
	{
		if(!condition)
			throw new AssertionError(message);
	}
}
