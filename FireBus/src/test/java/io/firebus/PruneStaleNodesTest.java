package io.firebus;

import io.firebus.information.NodeInformation;
import io.firebus.information.StreamInformation;

//Verifies that directory entries for nodes with no address and no live connection
//(dead pod incarnations) are pruned by the ConnectionManager maintenance loop,
//while the local node is kept.
public class PruneStaleNodesTest
{
	protected static final String NETWORK = "firebustest_prune";
	protected static final int GHOST_ID = 888888;

	public static void main(String[] args) throws Exception
	{
		Firebus fb = new Firebus(0, NETWORK, "testpassword");
		try
		{
			ConnectionManager cm = fb.nodeCore.getConnectionManager();

			NodeInformation ghost = fb.nodeCore.getDirectory().getOrCreateNodeInformation(GHOST_ID);
			ghost.addFunctionInformation("db", new StreamInformation(ghost, "db"));

			cm.staleNodeLimit = -1; //Prune anything unseen (i.e. all addressless, connectionless nodes)

			//The maintenance loop only checks the directory every 30s (gated by lastPruneCheck);
			//reset it so the next tick - within one 500ms maintenance interval - runs the prune.
			cm.lastPruneCheck = 0;

			//Wait for the running maintenance loop to prune the ghost
			long deadline = System.currentTimeMillis() + 10000;
			while(fb.nodeCore.getDirectory().getNodeById(GHOST_ID) != null && System.currentTimeMillis() < deadline)
			{
				cm.lastPruneCheck = 0; //Re-force the prune gate open in case a tick missed it
				Thread.sleep(100);
			}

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