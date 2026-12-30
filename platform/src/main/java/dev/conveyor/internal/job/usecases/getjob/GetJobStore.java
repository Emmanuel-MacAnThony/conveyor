package dev.conveyor.internal.job.usecases.getjob;

import dev.conveyor.internal.job.domain.Job;
import dev.conveyor.internal.job.domain.JobId;
import dev.conveyor.internal.job.usecases.StoreError;
import dev.conveyor.pkg.Result;

import java.util.Optional;

/**
 * What reading a job needs from storage, and nothing more.
 *
 * <p>Not found is an empty Optional inside Ok, not an error: asking for a job that isn't
 * there is a normal answer. Err means the store couldn't answer at all.
 */
public interface GetJobStore {

    Result<Optional<Job>, StoreError> get(JobId id);
}
