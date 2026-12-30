package dev.conveyor.internal.job.usecases.submitjob;

import dev.conveyor.internal.job.domain.JobId;

/**
 * The success side of a submit: the job is ours. Both kinds reply 202 with the id, so the
 * customer can't tell a retry from a first send, and doesn't need to.
 *
 * <p>{@code id()} is declared here so callers can read the id without caring which kind it
 * is. Each record already has an {@code id()} getter (records generate one per field), so
 * neither has to write it.
 */
public sealed interface Accepted {

    JobId id();

    /** A new job was saved. */
    record Created(JobId id) implements Accepted {}

    /** A retry: same key, same request. This is the original job. */
    record Existing(JobId id) implements Accepted {}
}
