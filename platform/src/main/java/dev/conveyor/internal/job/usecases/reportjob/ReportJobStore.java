package dev.conveyor.internal.job.usecases.reportjob;

import dev.conveyor.internal.job.domain.Job;
import dev.conveyor.internal.job.domain.JobId;
import dev.conveyor.internal.job.usecases.StoreError;
import dev.conveyor.pkg.Result;

import java.time.Instant;
import java.util.function.UnaryOperator;

/**
 * What reporting needs from storage: check the lease and apply the change as one step, so
 * the reaper can't take the job back between the check and the write.
 */
public interface ReportJobStore {

    /**
     * If this account's job {@code id} is still held on {@code leaseNumber} at {@code now},
     * replaces it with {@code change} applied to it. A job that comes out QUEUED goes to the
     * back of its line.
     *
     * <p>The change is passed in, not the report, so the rules for what each report does stay
     * in ReportJob and Job; the store only guarantees the check and the write happen together.
     */
    Result<Recording, StoreError> record(JobId id, String account, long leaseNumber, Instant now,
                                         UnaryOperator<Job> change);

    sealed interface Recording {
        /** Applied; {@code job} is the job as now stored. */
        record Recorded(Job job) implements Recording {}

        /** Not applied; {@code reason} says why (e.g. "lease expired at ..."). */
        record Refused(String reason) implements Recording {}
    }
}
