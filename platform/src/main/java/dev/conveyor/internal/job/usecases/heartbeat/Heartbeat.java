package dev.conveyor.internal.job.usecases.heartbeat;

import dev.conveyor.internal.job.usecases.StoreError.Unavailable;
import dev.conveyor.internal.job.usecases.claimjob.ClaimJob;
import dev.conveyor.internal.job.usecases.heartbeat.HeartbeatError.LeaseLost;
import dev.conveyor.internal.job.usecases.heartbeat.HeartbeatError.StoreUnavailable;
import dev.conveyor.internal.job.usecases.heartbeat.HeartbeatStore.Extension.Extended;
import dev.conveyor.internal.job.usecases.heartbeat.HeartbeatStore.Extension.Refused;
import dev.conveyor.pkg.Result;
import dev.conveyor.pkg.Result.Err;
import dev.conveyor.pkg.Result.Ok;

import java.time.Clock;
import java.time.Instant;

/** Keeps a worker's lease alive while its job runs. */
public class Heartbeat {

    private final HeartbeatStore store;
    private final Clock clock;

    public Heartbeat(HeartbeatStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    /** The new expiry, or why the worker no longer owns the job. */
    public Result<Instant, HeartbeatError> beat(HeartbeatCommand command) {
        // One reading of the clock for both: the check and the new expiry describe the same
        // moment. Each beat gives a full fresh lease from now, the same length as a claim.
        Instant now = clock.instant();
        Instant newExpiry = now.plus(ClaimJob.LEASE_LENGTH);

        return switch (store.extendLease(command.jobId(), command.account(), command.leaseNumber(), now, newExpiry)) {
            case Ok(Extended extended) -> Result.ok(extended.expiresAt());
            // Every refusal means the same thing to the worker: stop, and don't report.
            case Ok(Refused refused) -> Result.err(new LeaseLost(refused.reason()));
            // Not a lost lease: the worker may still own the job, so it should beat again.
            case Err(Unavailable unavailable) -> Result.err(new StoreUnavailable(unavailable.reason()));
        };
    }
}
