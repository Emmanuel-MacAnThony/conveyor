package dev.conveyor.internal.job.domain;

/** Where a job is in its lifecycle. The allowed moves between these come in the next step. */
public enum JobStatus {
    QUEUED,
    LEASED,
    RETRY_WAIT,
    SUCCEEDED,
    FAILED
}
