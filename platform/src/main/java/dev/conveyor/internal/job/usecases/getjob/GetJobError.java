package dev.conveyor.internal.job.usecases.getjob;

import dev.conveyor.internal.job.domain.JobId;

/** Every way reading a job can fail. Each one gets its own HTTP reply. */
public sealed interface GetJobError {

    /** The id isn't shaped like {@code s0-g1-42}. The store was never asked. */
    record InvalidJobId(String message) implements GetJobError {}

    /**
     * No such job, or it belongs to another account. Both reply the same, so nobody can
     * probe ids to learn that another customer's job exists.
     */
    record NotFound(JobId id) implements GetJobError {}

    /** The store couldn't answer: shard down, disk error. Worth retrying. */
    record StoreUnavailable(String reason) implements GetJobError {}
}
