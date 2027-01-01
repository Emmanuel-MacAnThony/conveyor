package dev.conveyor.internal.job.usecases.claimjob;

/** Every way claiming can fail. "Nothing waiting" isn't one: it's a normal, empty answer. */
public sealed interface ClaimError {

    /** The store couldn't answer. The worker should wait a moment and ask again. */
    record StoreUnavailable(String reason) implements ClaimError {}
}
