package dev.conveyor.internal.job.usecases.submitjob;

/**
 * The error side of a submit: every failure we expect and handle. Nothing was saved in any
 * of them.
 *
 * <p>Bugs don't belong here. They stay exceptions and become a 500 at the edge.
 */
public sealed interface SubmitError {

    /** The customer sent something we can't accept. Their fix. */
    record InvalidRequest(String message) implements SubmitError {}

    /** The idempotency key already belongs to a job asking for different work. Their bug. */
    record KeyReused() implements SubmitError {}

    /**
     * The store couldn't save (disk error, shard down, timeout). Ours, and usually brief:
     * the customer retries later with the same key, which is safe.
     */
    record StoreUnavailable(String reason) implements SubmitError {}
}
