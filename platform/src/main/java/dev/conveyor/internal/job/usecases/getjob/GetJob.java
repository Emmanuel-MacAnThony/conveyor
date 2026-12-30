package dev.conveyor.internal.job.usecases.getjob;

import dev.conveyor.internal.job.domain.Job;
import dev.conveyor.internal.job.domain.JobId;
import dev.conveyor.internal.job.usecases.StoreError.Unavailable;
import dev.conveyor.internal.job.usecases.getjob.GetJobError.InvalidJobId;
import dev.conveyor.internal.job.usecases.getjob.GetJobError.NotFound;
import dev.conveyor.internal.job.usecases.getjob.GetJobError.StoreUnavailable;
import dev.conveyor.pkg.Result;
import dev.conveyor.pkg.Result.Err;
import dev.conveyor.pkg.Result.Ok;

import java.util.Optional;

/** Reads one job for the account that owns it. */
public class GetJob {

    private final GetJobStore store;

    public GetJob(GetJobStore store) {
        this.store = store;
    }

    public Result<Job, GetJobError> get(GetJobQuery query) {
        // Check the shape first, so garbage never reaches the store.
        Optional<JobId> id = JobId.parse(query.rawId());
        if (id.isEmpty()) {
            return Result.err(new InvalidJobId("job id must look like s0-g1-42"));
        }

        return switch (store.get(id.get())) {
            case Ok(Optional<Job> found) -> ownedBy(query.account(), id.get(), found);
            case Err(Unavailable unavailable) -> Result.err(new StoreUnavailable(unavailable.reason()));
        };
    }

    /**
     * The job, if it exists and belongs to {@code account}. Ids are guessable and carry no
     * account, so without this anyone could read any job by typing its id. Another
     * account's job is NotFound, not "forbidden": a different answer would tell a stranger
     * the id is real.
     */
    private static Result<Job, GetJobError> ownedBy(String account, JobId id, Optional<Job> found) {
        if (found.isEmpty() || !found.get().account().equals(account)) {
            return Result.err(new NotFound(id));
        }
        return Result.ok(found.get());
    }
}
