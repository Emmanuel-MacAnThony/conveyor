package dev.conveyor.internal.job.usecases.heartbeat;

import dev.conveyor.internal.job.domain.JobId;

/**
 * A worker saying "I'm still on this job".
 *
 * @param account     whose function the worker runs. A job of another account is treated
 *                    as not found, so no worker can keep someone else's job alive.
 * @param leaseNumber the lease the worker got at claim. Only the current one counts.
 */
public record HeartbeatCommand(String account, JobId jobId, long leaseNumber) {
}
