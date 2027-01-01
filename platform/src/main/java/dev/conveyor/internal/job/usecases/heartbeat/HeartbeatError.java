package dev.conveyor.internal.job.usecases.heartbeat;

/** Every way a heartbeat can fail. The two need opposite reactions from the worker. */
public sealed interface HeartbeatError {

    /**
     * The worker no longer owns the job: unknown, not leased, an old lease, or expired. It
     * must stop and never report a result. One error for all four, because the worker does
     * the same thing for each; the reason is for logs.
     */
    record LeaseLost(String reason) implements HeartbeatError {}

    /** The queue couldn't answer. The worker still owns the job and should try again soon. */
    record StoreUnavailable(String reason) implements HeartbeatError {}
}
