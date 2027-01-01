package dev.conveyor.internal.job.usecases.reportjob;

/** Every way a report can be turned down. */
public sealed interface ReportError {

    /**
     * The worker doesn't own the job any more (lease expired, replaced, or the job is
     * already finished). Its result is dropped; the job runs again or already ran.
     */
    record LeaseLost(String reason) implements ReportError {}

    /** The store couldn't answer. The worker still owns the job and should report again. */
    record StoreUnavailable(String reason) implements ReportError {}
}
