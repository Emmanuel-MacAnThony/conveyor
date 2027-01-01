package dev.conveyor.internal.job.usecases.claimjob;

import dev.conveyor.internal.job.domain.Job;
import dev.conveyor.internal.job.usecases.StoreError.Unavailable;
import dev.conveyor.internal.job.usecases.claimjob.ClaimError.StoreUnavailable;
import dev.conveyor.pkg.Result;
import dev.conveyor.pkg.Result.Err;
import dev.conveyor.pkg.Result.Ok;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/** Hands a worker the next job of its function, leased to it alone. */
public class ClaimJob {

    /**
     * How long a worker holds a job without checking in. The worker heartbeats every third
     * of this (10 s), so it can miss two heartbeats, say in a GC pause, without losing the
     * job; a worker that really died has its job back in the line within about 30 s.
     */
    public static final Duration LEASE_LENGTH = Duration.ofSeconds(30);

    private final ClaimJobStore store;
    private final Clock clock;

    public ClaimJob(ClaimJobStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    public Result<Optional<Job>, ClaimError> claim(ClaimJobQuery query) {
        // The queue's clock decides when the lease ends, never the worker's: worker clocks
        // drift, and one running fast would keep jobs it should have lost.
        Instant leaseExpiresAt = clock.instant().plus(LEASE_LENGTH);

        return switch (store.claimNext(query.account(), query.function(), leaseExpiresAt)) {
            case Ok(Optional<Job> job) -> Result.ok(job);
            case Err(Unavailable unavailable) -> Result.err(new StoreUnavailable(unavailable.reason()));
        };
    }
}
