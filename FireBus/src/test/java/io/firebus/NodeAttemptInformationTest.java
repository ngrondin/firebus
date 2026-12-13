package io.firebus;

import io.firebus.information.NodeAttemptInformation;

//Verifies the backoff and give-up behaviour of per-node connection attempt tracking.
public class NodeAttemptInformationTest
{
	public static void main(String[] args)
	{
		NodeAttemptInformation attempt = new NodeAttemptInformation(123);
		check(attempt.isDueToTry(), "Fresh attempt should be due");
		check(attempt.tries() == 0, "Fresh attempt should have no failures");

		attempt.connectionFailed();
		check(attempt.tries() == 1, "Failure should be counted");
		check(!attempt.isDueToTry(), "Should back off instead of being immediately due again");

		while(!attempt.isGivenUp())
			attempt.connectionFailed();
		check(attempt.isGivenUp(), "Should give up after too many consecutive failures");
		check(!attempt.isDueToTry(), "A given up attempt should never be due");

		attempt.connectionSucceeded();
		check(!attempt.isGivenUp(), "Success should clear the give-up state");
		check(attempt.tries() == 0, "Success should reset the failure count");
		check(attempt.isDueToTry(), "A reset attempt should be due");

		System.out.println("NodeAttemptInformationTest OK");
	}

	protected static void check(boolean condition, String message)
	{
		if(!condition)
			throw new AssertionError(message);
	}
}