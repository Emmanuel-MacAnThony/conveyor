package dev.conveyor.agent.usecases.runjob;

/**
 * How a job went. Every possible answer from the customer, including no answer, ends up as
 * exactly one of these, so there's no separate error type.
 */
public sealed interface Outcome {

    /** The handler finished. {@code result} is its reply body. */
    record Succeeded(String result) implements Outcome {}

    /** Failed, and retrying would fail the same way: the job goes straight to FAILED. */
    record Permanent(String reason) implements Outcome {}

    /** Failed, but might work next time: the job is retried after a backoff. */
    record TryAgain(String reason) implements Outcome {}
}
