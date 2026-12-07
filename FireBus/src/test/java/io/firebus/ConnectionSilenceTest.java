package io.firebus;

import io.firebus.exceptions.FunctionErrorException;
import io.firebus.information.ServiceInformation;
import io.firebus.interfaces.ServiceProvider;

//Verifies that an active connection that carried traffic and then goes silent
//for longer than Connection.SILENCE_LIMIT is closed as presumed half-open.
public class ConnectionSilenceTest
{
	protected static final String NETWORK = "firebustest_silence";

	public static void main(String[] args) throws Exception
	{
		long originalLimit = Connection.SILENCE_LIMIT;
		Connection.SILENCE_LIMIT = 3000;
		Firebus fb1 = null;
		Firebus fb2 = null;
		try
		{
			fb2 = new Firebus(0, NETWORK, "testpassword");
			fb2.registerServiceProvider("ping", new ServiceProvider() {
				public Payload service(Payload payload) throws FunctionErrorException {
					return new Payload("pong:" + payload.getString());
				}
				public ServiceInformation getServiceInformation() { return null; }
			}, 10);

			fb1 = new Firebus(0, NETWORK, "testpassword");
			fb1.addKnownNodeAddress("127.0.0.1", fb2.nodeCore.getConnectionManager().getPort());
			long deadline = System.currentTimeMillis() + 15000;
			while(!fb1.nodeCore.getConnectionManager().hasConnectionForNode(fb2.nodeCore.getNodeId()) && System.currentTimeMillis() < deadline)
				Thread.sleep(200);
			check(fb1.nodeCore.getConnectionManager().hasConnectionForNode(fb2.nodeCore.getNodeId()), "No connection to node 2");

			//Generate traffic on the connection
			Payload response = fb1.requestService("ping", new Payload("hello"), 10000);
			check(response != null && response.getString().startsWith("pong:"), "Ping service should respond, got: " + (response != null ? response.getString() : "null"));

			Connection conn = null;
			for(Connection c: fb1.nodeCore.getConnectionManager().getConnections())
				if(c.getRemoteNodeId() == fb2.nodeCore.getNodeId() && c.isActive())
					conn = c;
			check(conn != null, "No active connection found");

			//Wait past the silence limit plus the 500ms maintenance interval
			Thread.sleep(5000);
			check(!conn.isActive() || conn.isClosing() || conn.isDead(),
				"Connection should have been closed after " + Connection.SILENCE_LIMIT + "ms of silence, state: " + conn.getStateAsString());

			System.out.println("ConnectionSilenceTest OK (state: " + conn.getStateAsString() + ")");
		}
		finally
		{
			Connection.SILENCE_LIMIT = originalLimit;
			if(fb1 != null) fb1.close();
			if(fb2 != null) fb2.close();
		}
	}

	protected static void check(boolean condition, String message)
	{
		if(!condition)
			throw new AssertionError(message);
	}
}
