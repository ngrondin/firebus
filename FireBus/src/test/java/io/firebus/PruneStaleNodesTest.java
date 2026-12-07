package io.firebus;

import io.firebus.information.NodeInformation;
import io.firebus.information.StreamInformation;

//Verifies that directory entries for nodes with no address and no live connection
//(dead pod incarnations) are pruned, while the local node is kept.
public class PruneStaleNodesTest
{
	protected static final String NETWORK = "firebustest_prune";
	protected static final int GHOST_ID = 888888;

	public static void main(String[] args)
	{
		Firebus fb = new Firebus(0, NETWORK, "testpassword");
		try
		{
			ConnectionManager cm = fb.nodeCore.getConnectionManager();

			NodeInformation ghost = fb.nodeCore.getDirectory().getOrCreateNodeInformation(GHOST_ID);
			ghost.addFunctionInformation("db", new StreamInformation(ghost, "db"));

			cm.staleNodeLimit = -1; //Prune anything unseen (i.e. all addressless, connectionless nodes)
			cm.pruneStaleNodes();

			check(fb.nodeCore.getDirectory().getNodeById(GHOST_ID) == null, "Ghost node should have been pruned");
			check(fb.nodeCore.getDirectory().getNodeById(fb.nodeCore.getNodeId()) != null, "Local node must not be pruned");

			System.out.println("PruneStaleNodesTest OK");
		}
		finally
		{
			fb.close();
		}
	}

	protected static void check(boolean condition, String message)
	{
		if(!condition)
			throw new AssertionError(message);
	}
}
