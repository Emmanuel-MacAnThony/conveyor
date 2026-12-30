package dev.conveyor.internal.job.domain;

/** Where a job is in its lifecycle, and which moves between statuses are allowed. */
public enum JobStatus {
    QUEUED,
    LEASED,
    RETRY_WAIT,
    SUCCEEDED,
    FAILED;

    /**
     * True if a job may go from this status to {@code next}: only the arrows in the
     * lifecycle diagram (CONVEYOR.md).
     *
     * <p>Answers yes or no instead of throwing, because only the caller knows what a refused
     * move means. Re-running a job that succeeded is the customer's mistake (an error value,
     * 409); a worker report that skips a step is our bug (an exception).
     */
    public boolean canMoveTo(JobStatus next) {
        // A switch with no default: add a sixth status and this stops compiling until
        // someone decides where it can go.
        return switch (this) {
            case QUEUED -> next == LEASED;
            case LEASED -> next == SUCCEEDED     // the handler succeeded
                    || next == RETRY_WAIT        // "try again", attempts left
                    || next == FAILED            // "permanent", or the last attempt failed
                    || next == QUEUED;           // lease expired, or the runner released it
            case RETRY_WAIT -> next == QUEUED;   // backoff passed. Never straight to LEASED:
                                                 // claims only look at QUEUED.
            case FAILED -> next == QUEUED;       // customer re-run
            case SUCCEEDED -> false;             // finished for good
        };
    }
}
