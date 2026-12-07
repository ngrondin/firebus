package io.firebus;

import io.firebus.exceptions.FunctionErrorException;
import io.firebus.information.FunctionInformation;
import io.firebus.information.NodeInformation;
import io.firebus.information.StreamInformation;
import io.firebus.interfaces.StreamHandler;
import io.firebus.interfaces.StreamProvider;

//Verifies that a node with no address and no connection (a "ghost", e.g. a dead pod
//incarnation) is not used as a stream candidate while a reachable provider exists,
//and is only used as a last resort when no reachable provider is known.
public class GhostCandidateTest
{
	protected static final String NETWORK = "firebustest_ghost";
	protected static final int GHOST_ID = 999999;

	public static void main(String[] args) throws Exception
	{
		Firebus provider = new Firebus(0, NETWORK, "testpassword");
		Firebus requestor = null;
		try
		{
			provider.registerStreamProvider("db", new StreamProvider() {
				public Payload acceptStream(Payload payload, StreamEndpoint streamEndpoint) throws FunctionErrorException {
					streamEndpoint.setHandler(new StreamHandler() {
						public void receiveStreamData(Payload p) { }
						public void streamClosed() { }
						public void streamError(FunctionErrorException error) { }
					});
					return new Payload();
				}
				public StreamInformation getStreamInformation() { return null; }
				public int getStreamIdleTimeout() { return 10000; }
			}, 60);

			requestor = new Firebus(0, NETWORK, "testpassword");
			requestor.addKnownNodeAddress("127.0.0.1", provider.nodeCore.getConnectionManager().getPort());
			long deadline = System.currentTimeMillis() + 15000;
			while(!requestor.nodeCore.getConnectionManager().hasConnectionForNode(provider.nodeCore.getNodeId()) && System.currentTimeMillis() < deadline)
				Thread.sleep(200);
			check(requestor.nodeCore.getConnectionManager().hasConnectionForNode(provider.nodeCore.getNodeId()), "No connection to provider");

			//Seed a ghost node that advertises "db" but has no address and no connection
			NodeInformation ghost = requestor.nodeCore.getDirectory().getOrCreateNodeInformation(GHOST_ID);
			ghost.addFunctionInformation("db", new StreamInformation(ghost, "db"));

			//Make sure the real provider's "db" function is in the directory
			deadline = System.currentTimeMillis() + 15000;
			while(System.currentTimeMillis() < deadline)
			{
				requestor.getNodeInformation(provider.nodeCore.getNodeId());
				NodeInformation providerNi = requestor.nodeCore.getDirectory().getNodeById(provider.nodeCore.getNodeId());
				if(providerNi != null && providerNi.getFunctionInformation("db") != null)
					break;
				Thread.sleep(500);
			}
			check(requestor.nodeCore.getDirectory().getNodeById(provider.nodeCore.getNodeId()) != null
				&& requestor.nodeCore.getDirectory().getNodeById(provider.nodeCore.getNodeId()).getFunctionInformation("db") != null,
				"Provider's db function not learned in directory");

			FunctionFinder finder = new FunctionFinder(requestor.nodeCore, "db");
			FunctionInformation fi = finder.findNext();
			check(fi != null, "Expected a candidate");
			check(fi.getNodeId() == provider.nodeCore.getNodeId(), "Expected the reachable provider, got node " + fi.getNodeId());
			check(requestor.nodeCore.getDirectory().getNodeById(GHOST_ID) != null, "Ghost should still be present in the directory");

			//Last resort: with no reachable provider offering "db", the ghost becomes the only candidate
			requestor.nodeCore.getDirectory().getNodeById(provider.nodeCore.getNodeId()).removeFunctionInformation("db");
			FunctionFinder lastResortFinder = new FunctionFinder(requestor.nodeCore, "db");
			lastResortFinder.refreshList();
			check(lastResortFinder.list.size() == 1 && lastResortFinder.list.get(0).getNodeId() == GHOST_ID,
				"Ghost should be the last-resort candidate, list size: " + lastResortFinder.list.size());

			System.out.println("GhostCandidateTest OK");
		}
		finally
		{
			if(requestor != null) requestor.close();
			provider.close();
		}
	}

	protected static void check(boolean condition, String message)
	{
		if(!condition)
			throw new AssertionError(message);
	}
}
