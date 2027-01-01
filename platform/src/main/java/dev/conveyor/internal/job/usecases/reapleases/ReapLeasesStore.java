package dev.conveyor.internal.job.usecases.reapleases;

import dev.conveyor.internal.job.usecases.StoreError;
import dev.conveyor.pkg.Result;

import java.time.Instant;

/**
 * What the reaper needs from storage.
 *
 * <p>The guarantees ReapLeases takes on trust, proven in ReapLeasesTest's Store tests: each
 * expired job is taken back in one step (so a heartbeat can't land halfway through), a job
 * put back in the line goes to the back, and no job ever ends up in its line twice.
 */
public interface ReapLeasesStore {

    /**
     * Takes back every LEASED job whose lease has run out by {@code now}: back to QUEUED at
     * the back of its line if it has attempts left, otherwise FAILED. Also puts every
     * RETRY_WAIT job whose wait is over by {@code now} at the back of its line.
     */
    Result<Reaped, StoreError> reapExpired(Instant now);
}
