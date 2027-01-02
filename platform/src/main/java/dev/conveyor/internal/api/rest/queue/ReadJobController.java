package dev.conveyor.internal.api.rest.queue;

import dev.conveyor.internal.api.rest.common.ApiError;
import dev.conveyor.internal.job.domain.Job;
import dev.conveyor.internal.job.domain.JobId;
import dev.conveyor.internal.job.usecases.StoreError.Unavailable;
import dev.conveyor.internal.job.usecases.getjob.GetJobStore;
import dev.conveyor.pkg.Result.Err;
import dev.conveyor.pkg.Result.Ok;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.Optional;

/**
 * {@code GET /jobs/{id}} on the queue: a plain read by id, for the api. The api's GetJob
 * still checks the id's shape and the owner, so this only fetches.
 */
@RestController
class ReadJobController {

    private final GetJobStore store;

    ReadJobController(GetJobStore store) {
        this.store = store;
    }

    @GetMapping("/jobs/{id}")
    ResponseEntity<?> read(@PathVariable("id") String id) {
        Optional<JobId> jobId = JobId.parse(id);
        if (jobId.isEmpty()) {
            return notFound(id);     // the api checks the shape first; this is a safety net
        }
        return switch (store.get(jobId.get())) {
            case Ok(Optional<Job> job) when job.isPresent() -> ResponseEntity.ok(QueueWire.JobView.of(job.get()));
            case Ok(Optional<Job> none) -> notFound(id);
            case Err(Unavailable unavailable) -> QueueReplies.storeUnavailable(unavailable.reason());
        };
    }

    private static ResponseEntity<ApiError> notFound(String id) {
        return QueueReplies.error(HttpStatus.NOT_FOUND, "not_found", "job " + id + " not found");
    }
}
