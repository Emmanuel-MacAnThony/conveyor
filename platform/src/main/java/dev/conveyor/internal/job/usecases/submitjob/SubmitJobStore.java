package dev.conveyor.internal.job.usecases.submitjob;

import dev.conveyor.internal.job.domain.Job;
import dev.conveyor.internal.job.domain.JobId;
import dev.conveyor.pkg.Result;

/**
 * What submitting a job needs from storage, and nothing more. Each use case declares its
 * own small interface like this; the real store implements all of them.
 *
 * <p>SubmitJobTest mocks this interface in its Logic tests and trusts the guarantees below.
 * Its Store tests prove them against the real store (in memory now, the disk log from ch 6).
 */
public interface SubmitJobStore {

    /** The next unused id on this shard and generation. Never the same id twice, even across threads. */
    JobId nextId();

    /**
     * Saves the job unless its (account, idempotency key) already belongs to another job.
     *
     * <p>Checking the key and saving happen as one atomic step. If they were two calls,
     * two requests with the same key arriving together could both see "unused" and both
     * save, creating two jobs for one key. Jobs without a key are always saved.
     *
     * <p>A taken key is a normal outcome (Ok, Duplicate). Only failing to store at all is
     * an Err. Implementations return Err for failures they can foresee, never throw them.
     */
    Result<InsertResult, StoreError> insert(Job job);

    sealed interface InsertResult {
        /** The job was saved. */
        record Inserted() implements InsertResult {}

        /** Nothing was saved: the key already belongs to {@code existing}. */
        record Duplicate(Job existing) implements InsertResult {}
    }

    sealed interface StoreError {
        /** Nothing could be stored: disk error, shard down, timeout. */
        record Unavailable(String reason) implements StoreError {}
    }
}
