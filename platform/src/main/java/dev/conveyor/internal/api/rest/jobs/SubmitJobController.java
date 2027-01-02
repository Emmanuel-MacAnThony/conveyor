package dev.conveyor.internal.api.rest.jobs;

import dev.conveyor.internal.api.rest.common.ApiError;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.conveyor.internal.job.domain.JobId;
import dev.conveyor.internal.job.usecases.submitjob.Accepted;
import dev.conveyor.internal.job.usecases.submitjob.SubmitError;
import dev.conveyor.internal.job.usecases.submitjob.SubmitError.InvalidRequest;
import dev.conveyor.internal.job.usecases.submitjob.SubmitError.KeyReused;
import dev.conveyor.internal.job.usecases.submitjob.SubmitError.StoreUnavailable;
import dev.conveyor.internal.job.usecases.submitjob.SubmitJob;
import dev.conveyor.internal.job.usecases.submitjob.SubmitJobCommand;
import dev.conveyor.pkg.Result;
import dev.conveyor.pkg.Result.Err;
import dev.conveyor.pkg.Result.Ok;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.util.Optional;

/**
 * {@code POST /jobs}. Translates HTTP into a SubmitJob call and the result back into HTTP.
 * No decisions are made here; they all live in SubmitJob.
 *
 * <p>One controller per use case, so each use case's HTTP test loads only its own controller.
 */
@RestController
public class SubmitJobController {

    private static final Logger LOG = LoggerFactory.getLogger(SubmitJobController.class);

    /** Until API keys exist, every request belongs to this account. */
    public static final String DEMO_ACCOUNT = "demo";

    /**
     * The body as the customer sent it. The payload stays a raw JSON tree because we never
     * look inside it; it's the customer's input to their own handler.
     */
    record SubmitJobRequest(String function, String type, JsonNode payload) {}

    record JobAccepted(@JsonProperty("job_id") String jobId) {}

    private final SubmitJob submitJob;

    SubmitJobController(SubmitJob submitJob) {
        this.submitJob = submitJob;
    }

    // consumes: anything that isn't JSON gets 415 from Spring before this method runs.
    @PostMapping(path = "/jobs", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> submit(@RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
                             @RequestBody SubmitJobRequest request) {
        Result<Accepted, SubmitError> result = submitJob.submit(new SubmitJobCommand(
                DEMO_ACCOUNT,
                Optional.ofNullable(idempotencyKey),
                request.function(),
                request.type(),
                payloadOf(request)));

        // Every outcome, success and error, is listed. If SubmitJob gains a new one, this
        // switch stops compiling until it's given an HTTP reply.
        return switch (result) {
            // Created and Existing reply the same: a retry gets exactly the first reply,
            // so customers need no special case.
            case Ok(Accepted accepted) -> accepted(accepted.id());
            case Err(InvalidRequest invalid) ->
                    ApiError.reply(HttpStatus.BAD_REQUEST, "invalid_request", invalid.message());
            case Err(KeyReused _) -> ApiError.reply(HttpStatus.CONFLICT, "key_reused",
                    "this Idempotency-Key already belongs to a different request");
            case Err(StoreUnavailable unavailable) -> storeUnavailable(unavailable.reason());
        };
    }

    /**
     * 503 with Retry-After: the customer should try again shortly, with the same key. The
     * reason (e.g. "disk full") goes to our logs, not the reply; it describes our internals.
     */
    private static ResponseEntity<ApiError> storeUnavailable(String reason) {
        LOG.warn("job not saved, store unavailable: {}", reason);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, "1")
                .body(new ApiError("store_unavailable", "jobs can't be saved right now; retry with the same Idempotency-Key"));
    }

    /**
     * Canonical JSON text (keys sorted, no spaces), or empty if there was none. Both a
     * missing field and an explicit {@code "payload": null} count as none.
     */
    private static Optional<String> payloadOf(SubmitJobRequest request) {
        JsonNode payload = request.payload();
        if (payload == null || payload.isNull()) {
            return Optional.empty();
        }
        return Optional.of(CanonicalJson.of(payload));
    }

    private static ResponseEntity<JobAccepted> accepted(JobId id) {
        return ResponseEntity.accepted()
                .location(URI.create("/jobs/" + id.value()))
                .body(new JobAccepted(id.value()));
    }
}
