package io.firebus;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Random;

import javax.crypto.SecretKey;

import io.firebus.data.DataList;
import io.firebus.data.DataMap;
import io.firebus.information.KnownAddressInformation;
import io.firebus.information.NodeAttemptInformation;
import io.firebus.information.NodeInformation;
import io.firebus.interfaces.ConnectionListener;
import io.firebus.logging.Logger;


public class ConnectionManager extends Thread implements ConnectionListener
{
	protected int nodeId;
	protected String networkName;
	protected SecretKey secretKey;
	protected boolean quit;
	protected NodeCore nodeCore;
	protected ConnectionServer connectionServer;
	protected List<Connection> connections;
	protected ArrayList<KnownAddressInformation> knownAddresses;
	protected int minimumConnectedNodeCount;
	protected int maxConnectionLoad;
	protected Random rnd;
	protected long lastPruneCheck;
	protected long staleNodeLimit = 300000; // Nodes with no address and no connection are pruned after being unseen for this long
	public static final long IMMEDIATE_DEATH_LIMIT = 5000; // Connections established and then dropped within this window count as failed attempts, so unreachable nodes are backed off instead of retried in a tight loop
	protected HashMap<Integer, NodeAttemptInformation> nodeAttempts;

	
	public ConnectionManager(NodeCore nc, int nid, String n, SecretKey k) throws IOException
	{
		initialise(nc, nid, n, k, 0);
	}
	
	public ConnectionManager(NodeCore nc, int nid, String n, SecretKey k, int p) throws IOException
	{
		initialise(nc, nid, n, k, p);
	}
	
	protected void initialise(NodeCore nc, int nid, String n, SecretKey k, int p) throws IOException 
	{
		connections = new ArrayList<Connection>();
		knownAddresses = new ArrayList<KnownAddressInformation>();
		nodeAttempts = new HashMap<Integer, NodeAttemptInformation>();
		nodeCore = nc;
		nodeId = nid;
		networkName = n;
		secretKey = k;
		connectionServer = new ConnectionServer(this, p);
		rnd = new Random();
		quit = false;
		minimumConnectedNodeCount = 3;
		maxConnectionLoad = 50000;
		setName("fbConnMgr");
		start();		
	}

	/********* Getters ***********/
	
	public int getPort()
	{
		return connectionServer.getPort();
	}
	
	public Address getAddress()
	{
		try
		{
			return new Address(InetAddress.getLocalHost().getHostAddress(), connectionServer.getPort());
		} 
		catch (UnknownHostException e)
		{
			return null;
		}
	}
	
	public synchronized boolean hasConnectionForAddress(Address a)
	{
		for(Connection connection: connections)
			if(connection.remoteAddressEquals(a))
				return true;
		return false;
	}
	
	public synchronized boolean hasConnectionForNode(int nodeId) 
	{
		for(Connection connection: connections)
			if(connection.getRemoteNodeId() == nodeId)
				return true;
		return false;
	}
	
	public synchronized int getConnectedNodeCount()
	{
		ArrayList<Integer> connectedNodeIds = new ArrayList<Integer>();
		for(Connection connection: connections)
			if(!connectedNodeIds.contains(connection.getRemoteNodeId()))
					connectedNodeIds.add(connection.getRemoteNodeId());
		return connectedNodeIds.size();
	}
	
	protected synchronized List<Connection> getConnections()
	{
		return new ArrayList<Connection>(connections);
	}

	protected synchronized NodeAttemptInformation getNodeAttempt(int nodeId)
	{
		NodeAttemptInformation attempt = nodeAttempts.get(nodeId);
		if(attempt == null)
		{
			attempt = new NodeAttemptInformation(nodeId);
			nodeAttempts.put(nodeId, attempt);
		}
		return attempt;
	}
	
	/******* Management Loop ************/
	
	public void run()
	{
		while(!quit)
		{
			try 
			{
				Logger.finest("fb.connections.maintaining");	
				//Connecting to known addresses (or cleaning them up)
				for(int i = 0; i < knownAddresses.size(); i++)
				{
					KnownAddressInformation kai = knownAddresses.get(i);
					if(kai.shouldRemove())
					{
						Logger.info("fb.connections.maintaining.removeknownaddress", new DataMap("address", kai.getAddress().toString()));
						knownAddresses.remove(i);
						i--;
					}
					else if(!hasConnectionForAddress(kai.getAddress()) && kai.isDueToTry())
					{
						createConnection(kai.getAddress());
					}						
				}
				
				// Connecting to known nodes if required
				int connectedNodeCount = getConnectedNodeCount();
				for(NodeInformation ni: nodeCore.getDirectory().getNodes())
				{
					if(connectedNodeCount < minimumConnectedNodeCount && ni.getNodeId() != nodeId  &&  ni.getAddressCount() > 0 && !hasConnectionForNode(ni.getNodeId()) && getNodeAttempt(ni.getNodeId()).isDueToTry())
					{
						Logger.finest("fb.connections.creating.minimum");
						createConnection(ni.getAddress(0));
						connectedNodeCount++;
					}
				}					

				synchronized(this) {
					//Close Unhealthy connections and find unique best connection per node
					//HashMap<Integer, Connection> bestByNode = new HashMap<Integer, Connection>();
					for(Connection c: connections) 
					{
						//int remoteId = c.getRemoteNodeId();
						if(!c.isHealthy() && !c.isClosing()) 
						{
							c.close();						
						} 
						/*else if(remoteId != 0 && !c.isClosing())
						{
							Connection best = bestByNode.get(remoteId);
							if(best == null)
								bestByNode.put(remoteId, c);
							else if(c.getSentCount() + c.getRecvCount() > best.getSentCount() + best.getRecvCount())
								bestByNode.put(remoteId, c);							
						}*/
					}
					//Close non-best duplicates for each node
					/*for(Connection c: connections) 
					{
						int remoteId = c.getRemoteNodeId();
						if(remoteId != 0 && bestByNode.get(remoteId) != c && !c.isClosing() && !c.isDead()) 
						{
							Logger.info("fb.connections.dedup", new DataMap("conn", c.getId(), "node", remoteId));
							c.close();
						}
					}*/
				}

				//Prune node directory
				long now = System.currentTimeMillis();
				if(now - lastPruneCheck > 30000)
				{
					lastPruneCheck = now;
					List<NodeInformation> nodes = nodeCore.getDirectory().getNodes();
					for(NodeInformation ni: nodes)
					{
						if(ni.getNodeId() != nodeId && ni.getAddressCount() == 0 && !hasConnectionForNode(ni.getNodeId()) && now - ni.getLastSeen() > staleNodeLimit)
						{
							Logger.info("fb.directory.prune", new DataMap("node", ni.getNodeId(), "functions", ni.getFunctionCount(), "age", now - ni.getCreated()));
							nodeCore.getDirectory().deleteNode(ni);
						}
					}					
				}

				sleep(500);
			} 
			catch (Exception e) 
			{
				Logger.severe("fb.connections.maintaining", e);
			}
		}
	}
	
	/********* Event Handlers **********/

	public synchronized void socketReceived(Socket socket, int port)
	{
		try
		{
			Connection c = new Connection(socket, networkName, secretKey, nodeId, port, this);
			connections.add(c);
		}
		catch(Exception e)
		{
			Logger.severe("fb.connections.received", e);
		}
	}


	public synchronized void connectionCreated(Connection c)
	{
		nodeCore.getDirectory().processDiscoveredNode(c.getRemoteNodeId(),  c.getRemoteAddress());
	}
	
	public synchronized void connectionFailed(Connection c)
	{
		Address a = c.getRemoteAddress();
		if(a != null)
		{
			//Logger.warning("fb.connections.connfailed", new DataMap("conn", c.getId()));
			NodeInformation ni = nodeCore.getDirectory().getNodeByAddress(a); 
			if(ni != null) {
				//Logger.warning("fb.connections.removingaddr", new DataMap("address", a));
				ni.removeAddress(a); 
			}
			for(KnownAddressInformation kai: knownAddresses) {
				if(kai.getAddress().equals(a)) {
					kai.connectionFailed();
					if(c.remoteNodeId == c.localNodeId)
						kai.setAsSelf();
				}
			}
		}
		markNodeAttemptFailed(c);
	}

	protected void markNodeAttemptFailed(Connection c)
	{
		int remoteId = c.getRemoteNodeId();
		if(remoteId == 0)
		{
			Address a = c.getRemoteAddress();
			if(a != null)
			{
				NodeInformation ni = nodeCore.getDirectory().getNodeByAddress(a);
				if(ni != null)
					remoteId = ni.getNodeId();
			}
		}
		if(remoteId != 0 && remoteId != nodeId)
		{
			NodeAttemptInformation attempt = getNodeAttempt(remoteId);
			attempt.connectionFailed();
			Logger.info("fb.connections.nodefailed", new DataMap("node", remoteId, "tries", attempt.tries(), "givenup", attempt.isGivenUp()));
		}
	}
	
	public void messageReceived(Message m, Connection c)
	{
		int originatorId = m.getOriginatorId();
		int connectedId = c.getRemoteNodeId();
		if(originatorId != nodeId)
		{
			if(connectedId != originatorId)
			{
				NodeInformation originatorNode = nodeCore.getDirectory().getOrCreateNodeInformation(originatorId);
				originatorNode.addRepeater(connectedId);
			}
			else if(connectedId != 0)
			{
				//The node itself is talking to us, so it is reachable - clear any backoff state
				getNodeAttempt(connectedId).connectionSucceeded();
			}
			nodeCore.enqueue(m);
		}
		else
		{
			Logger.fine("fb.connections.blockedself");
		}
	}

	public synchronized void connectionClosed(Connection c)
	{
		//Logger.info("fb.connections.closed", new DataMap("conn", c.getId()));
		connections.remove(c);
		int remoteId = c.getRemoteNodeId();
		if(remoteId != 0 && remoteId != nodeId && c.isEstablished())
		{
			if(c.isFailed() && System.currentTimeMillis() - c.getInitTime() < IMMEDIATE_DEATH_LIMIT)
			{
				//The connection was established but the remote dropped it almost immediately,
				//treat it as a failed attempt so retries back off instead of spinning
				connectionFailed(c);
			}
			else
			{
				getNodeAttempt(remoteId).connectionSucceeded();
				Address a = c.getRemoteAddress();
				if(a != null) {
					for(KnownAddressInformation kai: knownAddresses) {
						if(kai.getAddress().equals(a)) {
							kai.connectionSucceeded();
						}
					}
				}
			}
		}
	}
	
	
	/********* Execution Services **********/
	
	public void addKnownNodeAddress(String a, int p)
	{
		boolean exists = false;
		Address address = new Address(a, p);
		for(KnownAddressInformation kai: knownAddresses) {
			if(kai.getAddress().equals(address))
				exists = true;
		}
		if(!exists) {
			KnownAddressInformation kai = new KnownAddressInformation(address);
			knownAddresses.add(kai);			
		}
	}	
	
	public void sendMessage(Message msg)
	{
		int destinationNodeId = msg.getDestinationId();
		Connection c = null;
		if(destinationNodeId != 0)
			c = getOrCreateConnectionForNode(destinationNodeId);

		if(c != null)
			c.sendMessage(msg);
		else
			broadcastToAllConnections(msg);
	}
	
	protected Connection getOrCreateConnectionForNode(int nodeId) 
	{
		Connection connection = getActiveConnectionForNodeId(nodeId);
		if(connection != null) return connection;
		
		connection = getAnyHealthyConnectionForNodeId(nodeId);
		if(connection != null) return connection; 
		
		NodeInformation ni = nodeCore.getDirectory().getNodeById(nodeId);
		if(ni == null) return null;

		if(getNodeAttempt(nodeId).isDueToTry()) {
			for(int i = 0; i < ni.getAddressCount() && connection == null; i++) {
				Logger.info("fb.connections.creating.directmessage");
				connection = createConnection(ni.getAddress(i));
			}
		}
		if(connection != null) return connection;
		
		for(int i = 0; i < ni.getRepeaterCount() && connection == null; i++) {
			connection = getActiveConnectionForNodeId(ni.getRepeater(i));
		}
		if(connection != null) return connection;
		
		for(int i = 0; i < ni.getRepeaterCount() && connection == null; i++) {
			NodeInformation repeater = nodeCore.getDirectory().getNodeById(ni.getRepeater(i));
			for(int j = 0; j < repeater.getAddressCount() && connection == null; j++) {
				Logger.fine("fb.connections.creating.repeatermessage");
				connection = createConnection(repeater.getAddress(j));
			}								
		}	
		return connection;
	}
	
	protected Connection getActiveConnectionForNodeId(int nodeId)
	{
		for(Connection connection: connections)
			if(connection.getRemoteNodeId() == nodeId && connection.isActive())  
				return connection;
		return null;
	}
	
	protected Connection getAnyHealthyConnectionForNodeId(int nodeId)
	{
		for(Connection connection: connections)
			if(connection.getRemoteNodeId() == nodeId && connection.isHealthy())  
				return connection;
		return null;
	}
	
	
	protected synchronized Connection createConnection(Address a) 
	{
		Connection c = new Connection(a, networkName, secretKey, nodeId, connectionServer.getPort(), this);
		connections.add(c);
		return c;
	}
	
	
	protected void broadcastToAllConnections(Message msg)
	{
		Logger.finer("fb.connections.broadcasting");
		List<Integer> sentToNodeIds = new ArrayList<Integer>();
		for(Connection c: connections) {
			if(c.isHealthy()) {
				int remoteNodeId = c.getRemoteNodeId();
				if(remoteNodeId != msg.getOriginatorId() && !sentToNodeIds.contains(remoteNodeId)) {
					c.sendMessage(msg);
					sentToNodeIds.add(remoteNodeId);
				}				
			}
		}
	}
	
	public void close()
	{
		try
		{
			quit = true;
			connectionServer.close();
			for(int i = connections.size() - 1; i >= 0; i--)
				connections.get(i).close();
		}
		catch(Exception e)
		{
			Logger.severe("fb.connections.closing", e);
		}
	}
	
	

	/******** Printers *********/
	
	public String getAddressStateString(int nodeId)
	{
		StringBuilder sb = new StringBuilder();
		sb.append(nodeId);
		sb.append(",a,");
		sb.append(getAddress().getIPAddress());
		sb.append(",");
		sb.append(getPort());
		sb.append("\r\n");
		return sb.toString();
	}

	public String toString()
	{
		StringBuilder sb = new StringBuilder();
		for(int i = 0; i < connections.size(); i++)
		{
			sb.append(connections.get(i) + "\r\n");
		}
		return sb.toString();
	}
	
	public DataMap getStatus()
	{
		DataMap status = new DataMap();
		DataMap connMap = new DataMap();
		for(Connection connection: connections) {
			connMap.put(String.valueOf(connection.getId()), connection.getStatus());
		}
		status.put("connections", connMap);
		DataList kaList = new DataList();
		for(KnownAddressInformation ka: knownAddresses) {
			kaList.add(ka.toString());
		}
		status.put("knownAddress", kaList);
		DataMap attemptMap = new DataMap();
		for(NodeAttemptInformation attempt: nodeAttempts.values()) {
			attemptMap.put(String.valueOf(attempt.getNodeId()), attempt.toString());
		}
		status.put("nodeAttempts", attemptMap);
		return status;
	}


}
