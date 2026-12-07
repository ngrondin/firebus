package io.firebus;

import java.util.ArrayList;
import java.util.List;

import io.firebus.data.DataMap;
import io.firebus.information.FunctionInformation;
import io.firebus.information.NodeInformation;
import io.firebus.logging.Logger;

public class FunctionFinder {
	protected static int subTimeout = 500;
	protected NodeCore nodeCore;
	protected String functionName;
	protected List<FunctionInformation> list;
	protected int tryPointer;
	protected int waitBeforeBroadcast = 0;
	protected long maxWait = -1; // -1 means unlimited; requestors set this to the time remaining in their overall timeout
	
	public FunctionFinder(NodeCore nc, String n) 
	{
		nodeCore = nc;
		functionName = n;
		refreshList();
	}
	
	public void setMaxWait(long ms)
	{
		maxWait = ms;
	}
	
	protected void refreshList()
	{
		list = new ArrayList<FunctionInformation>();
		tryPointer = 0;
		List<FunctionInformation> unreachable = new ArrayList<FunctionInformation>();
		for(NodeInformation ni: nodeCore.getDirectory().getNodes()) {
			FunctionInformation fi = ni.getFunctionInformation(functionName);
			if(fi != null) {
				boolean reachable = ni.getNodeId() == nodeCore.getNodeId()
					|| ni.getAddressCount() > 0
					|| nodeCore.getConnectionManager().hasConnectionForNode(ni.getNodeId());
				if(reachable)
					addToList(fi);
				else
					unreachable.add(fi); //No address and no connection; only usable as a last resort
			}
		}
		if(list.isEmpty())
			for(FunctionInformation fi: unreachable)
				addToList(fi);
	}
	
	protected void addToList(FunctionInformation fi)
	{
		for(int j = 0; j < list.size(); j++) {
			if(list.get(j).getCombinedRating() < fi.getCombinedRating()) {
				list.add(j, fi);
				return;
			}
		}
		list.add(fi);
	}
	
	protected void findMore()
	{
		Logger.fine("fb.funcfinder.broadcasting");
		int effectiveWait = maxWait < 0 ? subTimeout : (int)Math.min(subTimeout, maxWait);
		if(effectiveWait <= 0)
			return;
		if(waitBeforeBroadcast > 0)
			try{ Thread.sleep(Math.min(waitBeforeBroadcast, effectiveWait));} catch(Exception e) {}
		Message findMsg = new Message(0, nodeCore.getNodeId(), Message.MSGTYPE_GETFUNCTIONINFORMATION, functionName, null);
		try {
			nodeCore.getCorrelationManager().sendAndWait(findMsg, effectiveWait);
		} catch (InterruptedException e) {}
		waitBeforeBroadcast += 1000;
		refreshList();
	}
	
	public FunctionInformation findNext() 
	{
		FunctionInformation fi = null;
		if(tryPointer >= list.size()) 
			findMore();
		
		if(tryPointer < list.size())
		{
			fi = list.get(tryPointer);
			tryPointer++;
		} else {
			Logger.warning("fb.funcfinder.notfound", new DataMap("function", functionName, "listlen", list.size(), "pointer", tryPointer));
		}
		return fi;
	}

}
