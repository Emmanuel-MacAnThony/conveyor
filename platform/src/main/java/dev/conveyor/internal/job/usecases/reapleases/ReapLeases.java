package dev.conveyor.internal.job.usecases.reapleases;

import dev.conveyor.internal.job.usecases.StoreError.Unavailable;
import dev.conveyor.internal.job.usecases.reapleases.ReapError.StoreUnavailable;
import dev.conveyor.pkg.Result;
import dev.conveyor.pkg.Result.Err;
import dev.conveyor.pkg.Result.Ok;

import java.time.Clock;

/**
 * Takes jobs back from workers that stopped heartbeating. Without it, a job whose worker
 * died would stay LEASED forever and nobody would ever run it.
 */
public class ReapLeases {

    private final ReapLeasesStore store;
    private final Clock clock;

    public ReapLeases(ReapLeasesStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    /** One sweep. Meant to run every 10 s. */
    public Result<Reaped, ReapError> reap() {
        // The queue's clock, the same one that set every lease, so "expired" means the same
        // thing here as it did to the claim and the heartbeat.
        return switch (store.reapExpired(clock.instant())) {
            case Ok(Reaped reaped) -> Result.ok(reaped);
            case Err(Unavailable unavailable) -> Result.err(new StoreUnavailable(unavailable.reason()));
        };
    }
}
