package dev.conveyor.internal.job.usecases.enqueuejob;

import dev.conveyor.internal.job.domain.JobId;

/** The job is stored. The api replies the same to both, so a retry looks like a first send. */
public sealed interface Enqueued {

    JobId id();

    /** A new job was stored and put in its line. */
    record Created(JobId id) implements Enqueued {}

    /** A retry: same key, same request. This is the original job; nothing new was stored. */
    record Existing(JobId id) implements Enqueued {}
}
