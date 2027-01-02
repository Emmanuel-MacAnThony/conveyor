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

    /**
     * Like {@link #claim}, but if nothing is waiting, holds on until a job arrives or
     * {@code maxWait} passes (long polling). An idle worker gets a new job the moment it's
     * added, without asking over and over.
     */
    public Result<Optional<Job>, ClaimError> claimWaiting(ClaimJobQuery query, Duration maxWait) {
        // Real elapsed time, not the clock: the clock is for lease times (and is fixed in
        // tests); how long a request has been waiting is wall time on this machine.
        long deadline = System.nanoTime() + maxWait.toNanos();
        while (true) {
            // Read the line's version BEFORE trying. If a job arrives after this read, the
            // version moves and the wait below returns at once, so it can't be slept through.
            long seen = store.lineVersion(query.account(), query.function());
            Result<Optional<Job>, ClaimError> result = claim(query);
            if (gotJobOrFailed(result)) {
                return result;
            }
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0 || Thread.currentThread().isInterrupted()) {
                return result;     // waited long enough (or shutting down): "nothing"
            }
            // Woken when an id is added. Someone else may take it first; then we loop and wait
            // again for whatever time is left.
            store.awaitLineChange(query.account(), query.function(), seen, Duration.ofNanos(remaining));
        }
    }

    private static boolean gotJobOrFailed(Result<Optional<Job>, ClaimError> result) {
        return switch (result) {
            case Ok(Optional<Job> job) -> job.isPresent();
            case Err(ClaimError error) -> true;
        };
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
