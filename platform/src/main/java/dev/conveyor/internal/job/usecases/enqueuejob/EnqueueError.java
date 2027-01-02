package dev.conveyor.internal.job.usecases.enqueuejob;

/** Every way storing a job can fail. Nothing was stored in any of them. */
public sealed interface EnqueueError {

    /** The idempotency key already belongs to a job asking for different work. */
    record KeyReused() implements EnqueueError {}

    /** The store couldn't save. The api passes this on as 503; retrying with the same key is safe. */
    record StoreUnavailable(String reason) implements EnqueueError {}
}
