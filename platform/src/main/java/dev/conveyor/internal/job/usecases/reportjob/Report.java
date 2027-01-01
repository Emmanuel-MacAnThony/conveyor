package dev.conveyor.internal.job.usecases.reportjob;

/** What a worker says happened to the job it holds. */
public sealed interface Report {

    /** The handler returned 200. {@code result} is its response body. */
    record Succeeded(String result) implements Report {}

    /** The handler returned 422: this job will never work, don't retry it. */
    record Permanent(String reason) implements Report {}

    /** Anything else (5xx, timeout, unreachable): might work later. */
    record TryAgain(String reason) implements Report {}

    /** The worker never ran it (e.g. it's shutting down). Not the job's fault. */
    record Release() implements Report {}
}
