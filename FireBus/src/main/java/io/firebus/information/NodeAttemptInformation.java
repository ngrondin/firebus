package io.firebus.information;

//Tracks consecutive connection failures for a remote node so that unreachable
//nodes are backed off with increasing delays and eventually given up on,
//instead of being retried in a tight loop.
public class NodeAttemptInformation {
	public static final int MAX_FAILURES = 8; //After this many consecutive failures no further attempts are made until the node is seen again

	protected int nodeId;
	protected int failedCount;
	protected long nextTry;
	protected boolean givenUp;

	public NodeAttemptInformation(int nodeId) {
		this.nodeId = nodeId;
		failedCount = 0;
		nextTry = 0;
		givenUp = false;
	}

	public int getNodeId() {
		return nodeId;
	}

	public int tries() {
		return failedCount;
	}

	public boolean isDueToTry() {
		return !givenUp && System.currentTimeMillis() > nextTry;
	}

	public boolean isGivenUp() {
		return givenUp;
	}

	public synchronized void connectionFailed() {
		failedCount++;
		long now = System.currentTimeMillis();
		if(failedCount >= MAX_FAILURES) {
			givenUp = true;
		}
		else if(failedCount <= 3) {
			nextTry = now + 2000;
		}
		else if(failedCount <= 15) {
			nextTry = now + (2000 * (failedCount - 3));
		}
		else {
			nextTry = now + 30000;
		}
	}

	public synchronized void connectionSucceeded() {
		failedCount = 0;
		nextTry = 0;
		givenUp = false;
	}

	public String toString() {
		return "Node " + nodeId + ", failures: " + failedCount + (givenUp ? ", given up" : "");
	}
}