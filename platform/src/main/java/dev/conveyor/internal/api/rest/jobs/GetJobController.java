package dev.conveyor.internal.api.rest.jobs;

import dev.conveyor.internal.api.rest.common.ApiError;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.conveyor.internal.job.domain.Job;
import dev.conveyor.internal.job.domain.JobStatus;
import dev.conveyor.internal.job.usecases.getjob.GetJob;
import dev.conveyor.internal.job.usecases.getjob.GetJobError.InvalidJobId;
import dev.conveyor.internal.job.usecases.getjob.GetJobError.NotFound;
import dev.conveyor.internal.job.usecases.getjob.GetJobError.StoreUnavailable;
import dev.conveyor.internal.job.usecases.getjob.GetJobQuery;
import dev.conveyor.pkg.Result.Err;
import dev.conveyor.pkg.Result.Ok;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import static dev.conveyor.internal.api.rest.jobs.SubmitJobController.DEMO_ACCOUNT;

/**
 * {@code GET /jobs/{id}}. Translates HTTP into a GetJob call and the result back into HTTP.
 * No decisions are made here; they all live in GetJob.
 */
@RestController
public class GetJobController {

    private static final Logger LOG = LoggerFactory.getLogger(GetJobController.class);

    /**
     * What the customer sees. Built field by field instead of returning Job itself, so a
     * new internal field (lease number, idempotency key) never leaks into the API by
     * accident. The payload is left out: it can be large and sensitive, and a status
     * check doesn't need it.
     */
    record JobView(
            @JsonProperty("job_id") String jobId,
            String function,
            String type,
            JobStatus status,
            int attempts,
            @JsonProperty("max_attempts") int maxAttempts,
            int run,
            // Text, not Instant, so the format is ours (ISO-8601, UTC) and can't change
            // with a Jackson setting.
            @JsonProperty("created_at") String createdAt) {

        static JobView of(Job job) {
            return new JobView(job.id().value(), job.function(), job.type(), job.status(),
                    job.attempts(), job.maxAttempts(), job.run(), job.createdAt().toString());
        }
    }

    private final GetJob getJob;

    GetJobController(GetJob getJob) {
        this.getJob = getJob;
    }

    @GetMapping("/jobs/{id}")
    ResponseEntity<?> get(@PathVariable("id") String id) {
        // Every outcome is listed; a new GetJobError stops this compiling until it has a reply.
        return switch (getJob.get(new GetJobQuery(DEMO_ACCOUNT, id))) {
            case Ok(Job job) -> ResponseEntity.ok(JobView.of(job));
            case Err(InvalidJobId invalid) ->
                    ApiError.reply(HttpStatus.BAD_REQUEST, "invalid_job_id", invalid.message());
            // Our own wording, so it can't be confused with Spring's 404 for an unknown route.
            case Err(NotFound notFound) ->
                    ApiError.reply(HttpStatus.NOT_FOUND, "not_found", "job " + notFound.id() + " not found");
            case Err(StoreUnavailable unavailable) -> storeUnavailable(unavailable.reason());
        };
    }

    /** 503 with Retry-After. The reason goes to our logs, not the reply. */
    private static ResponseEntity<ApiError> storeUnavailable(String reason) {
        LOG.warn("job not read, store unavailable: {}", reason);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, "1")
                .body(new ApiError("store_unavailable", "jobs can't be read right now; retry shortly"));
    }
}
