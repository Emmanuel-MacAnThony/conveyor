package dev.conveyor.internal.job.usecases;

/**
 * Why a store couldn't do what was asked. Shared by every use case's store interface
 * (SubmitJobStore, GetJobStore, ...), so one store implementation reports failures one way
 * instead of through a different look-alike type per use case.
 */
public sealed interface StoreError {

    /** Nothing could be read or written: disk error, shard down, timeout. */
    record Unavailable(String reason) implements StoreError {}
}
