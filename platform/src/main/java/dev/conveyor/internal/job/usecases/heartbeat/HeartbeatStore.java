package dev.conveyor.internal.job.usecases.heartbeat;

import dev.conveyor.internal.job.domain.JobId;
import dev.conveyor.internal.job.usecases.StoreError;
import dev.conveyor.pkg.Result;

import java.time.Instant;

/**
 * What a heartbeat needs from storage: check the lease and extend it as one step. One step,
 * because the reaper may be taking the same job back at that moment; checked then extended
 * separately, both could win and two workers would own the job.
 */
public interface HeartbeatStore {

    Result<Extension, StoreError> extendLease(JobId id, String account, long leaseNumber,
                                              Instant now, Instant newExpiry);

    sealed interface Extension {
        /** The lease now runs until {@code expiresAt}. */
        record Extended(Instant expiresAt) implements Extension {}

        /** Not extended; {@code reason} says why (e.g. "lease expired at ..."). */
        record Refused(String reason) implements Extension {}
    }
}
