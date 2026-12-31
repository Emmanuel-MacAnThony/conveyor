package dev.conveyor.agent.usecases.runjob;

import dev.conveyor.agent.pkg.Result;

/**
 * What running a job needs from the customer's container: send it one job, get the answer.
 * RunJobTest mocks this in its Logic tests; HttpCustomer is the real one.
 */
public interface Customer {

    /**
     * The biggest result a handler may return. Part of the contract, so it lives here: the
     * same as our request cap, since a result bigger than any job we'd accept is a handler bug.
     */
    int MAX_RESULT_BYTES = 256 * 1024;

    Result<Reply, CallError> send(CustomerJob job);

    /** The handler answered: its HTTP status and body. What the status means is RunJob's call. */
    record Reply(int status, String body) {}

    /** The handler didn't give a usable answer. */
    sealed interface CallError {

        /** No answer within the timeout. */
        record TimedOut() implements CallError {}

        /** Couldn't talk to it at all: connection refused or reset, e.g. it's restarting. */
        record Unreachable(String reason) implements CallError {}

        /** It answered, but the body is over the result cap. */
        record BodyTooLarge() implements CallError {}
    }
}
