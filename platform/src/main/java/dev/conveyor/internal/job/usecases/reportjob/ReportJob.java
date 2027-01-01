package dev.conveyor.internal.job.usecases.reportjob;

import dev.conveyor.internal.job.domain.Job;
import dev.conveyor.internal.job.domain.JobStatus;
import dev.conveyor.internal.job.usecases.StoreError.Unavailable;
import dev.conveyor.internal.job.usecases.reportjob.Report.Permanent;
import dev.conveyor.internal.job.usecases.reportjob.Report.Release;
import dev.conveyor.internal.job.usecases.reportjob.Report.Succeeded;
import dev.conveyor.internal.job.usecases.reportjob.Report.TryAgain;
import dev.conveyor.internal.job.usecases.reportjob.ReportError.LeaseLost;
import dev.conveyor.internal.job.usecases.reportjob.ReportError.StoreUnavailable;
import dev.conveyor.internal.job.usecases.reportjob.ReportJobStore.Recording.Recorded;
import dev.conveyor.internal.job.usecases.reportjob.ReportJobStore.Recording.Refused;
import dev.conveyor.pkg.Result;
import dev.conveyor.pkg.Result.Err;
import dev.conveyor.pkg.Result.Ok;

import java.time.Clock;
import java.time.Instant;
import java.util.function.UnaryOperator;

/** Records what a worker says happened to its job. */
public class ReportJob {

    private final ReportJobStore store;
    private final Clock clock;
    private final Backoff backoff;

    public ReportJob(ReportJobStore store, Clock clock, Backoff backoff) {
        this.store = store;
        this.clock = clock;
        this.backoff = backoff;
    }

    /** The job's new status, or why the report was turned down. */
    public Result<JobStatus, ReportError> report(ReportCommand command) {
        // One clock reading: the lease check and the retry time describe the same moment.
        Instant now = clock.instant();

        // What the report does to the job. Built here, run by the store only after it has
        // checked the lease, inside the same atomic step.
        UnaryOperator<Job> change = switch (command.report()) {
            case Succeeded(String result) -> job -> job.succeeded(result);
            case Permanent(String reason) -> job -> job.failed(reason);
            // The wait depends on which attempt just failed, and only the stored job knows.
            case TryAgain(String reason) ->
                    job -> job.retryLater(reason, now.plus(backoff.delayAfter(job.attempts())));
            case Release _ -> Job::released;
        };

        return switch (store.record(command.jobId(), command.account(), command.leaseNumber(), now, change)) {
            case Ok(Recorded recorded) -> Result.ok(recorded.job().status());
            // Every refusal means the same to the worker: drop the result, don't report again.
            case Ok(Refused refused) -> Result.err(new LeaseLost(refused.reason()));
            // Not a lost lease: the worker may still own the job, so it should report again.
            case Err(Unavailable unavailable) -> Result.err(new StoreUnavailable(unavailable.reason()));
        };
    }
}
