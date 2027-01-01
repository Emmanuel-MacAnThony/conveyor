package dev.conveyor.internal.job.usecases.claimjob;

import dev.conveyor.internal.job.domain.Job;
import dev.conveyor.internal.job.usecases.StoreError;
import dev.conveyor.pkg.Result;

import java.time.Instant;
import java.util.Optional;

/**
 * What claiming a job needs from storage.
 *
 * <p>The guarantee ClaimJob takes on trust, proven in ClaimJobTest's Store tests: each job
 * is handed to exactly one caller, even when many claim at the same moment. That has to be
 * the store's job, because only the store can make "take the next one" a single step.
 */
public interface ClaimJobStore {

    /**
     * Takes the oldest QUEUED job of this account's function and leases it until
     * {@code leaseExpiresAt}. Ok(empty) when there's none waiting.
     */
    Result<Optional<Job>, StoreError> claimNext(String account, String function, Instant leaseExpiresAt);
}
