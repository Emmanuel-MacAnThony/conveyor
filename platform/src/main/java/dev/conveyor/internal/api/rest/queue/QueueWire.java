package dev.conveyor.internal.api.rest.queue;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.conveyor.internal.job.domain.Job;
import dev.conveyor.internal.job.domain.JobId;
import dev.conveyor.internal.job.domain.JobStatus;

import java.time.Instant;
import java.util.Optional;

/**
 * The JSON the queue speaks, in one place: its handlers read and write these, and the api's
 * client (HttpJobQueue) sends and parses the same records, so the two sides can't drift.
 *
 * <p>Payloads and results travel as JSON text inside a string: the queue never looks inside
 * them, and re-parsing could change their bytes. Times are ISO-8601 text in UTC.
 */
public final class QueueWire {

    private QueueWire() {
    }

    /** {@code POST /jobs}: a job the api has checked. */
    public record NewJob(
            String account,
            @JsonProperty("idempotency_key") String idempotencyKey,
            String function,
            String type,
            String payload) {}

    /** The reply to {@code POST /jobs}: 201 new, 200 an existing job with the same key. */
    public record JobIdReply(@JsonProperty("job_id") String jobId) {}

    /** {@code GET /jobs/{id}}: every field of the job, for the api to check and show. */
    public record JobView(
            @JsonProperty("job_id") String jobId,
            String account,
            @JsonProperty("idempotency_key") String idempotencyKey,
            String function,
            String type,
            String payload,
            String status,
            int attempts,
            @JsonProperty("max_attempts") int maxAttempts,
            @JsonProperty("lease_number") long leaseNumber,
            @JsonProperty("lease_expires_at") String leaseExpiresAt,
            @JsonProperty("retry_at") String retryAt,
            String result,
            @JsonProperty("last_error") String lastError,
            int run,
            @JsonProperty("created_at") String createdAt) {

        public static JobView of(Job job) {
            return new JobView(job.id().value(), job.account(), job.idempotencyKey().orElse(null),
                    job.function(), job.type(), job.payload(), job.status().name(),
                    job.attempts(), job.maxAttempts(), job.leaseNumber(),
                    textOf(job.leaseExpiresAt()), textOf(job.retryAt()),
                    job.result().orElse(null), job.lastError().orElse(null),
                    job.run(), job.createdAt().toString());
        }

        public Job toJob() {
            return new Job(new JobId(jobId), account, Optional.ofNullable(idempotencyKey),
                    function, type, payload, JobStatus.valueOf(status),
                    attempts, maxAttempts, leaseNumber,
                    instantOf(leaseExpiresAt), instantOf(retryAt),
                    Optional.ofNullable(result), Optional.ofNullable(lastError),
                    run, Instant.parse(createdAt));
        }

        // JSON has no "absent": an empty Optional travels as null and comes back as empty.
        private static String textOf(Optional<Instant> time) {
            return time.map(Instant::toString).orElse(null);
        }

        private static Optional<Instant> instantOf(String text) {
            return Optional.ofNullable(text).map(Instant::parse);
        }
    }

    /** {@code POST /claim}. */
    public record ClaimRequest(String account, String function) {}

    /** The reply to a claim: what the agent needs to run the job and hold its lease. */
    public record ClaimedJob(
            @JsonProperty("job_id") String jobId,
            String type,
            String payload,
            int attempt,
            @JsonProperty("lease_number") long leaseNumber,
            @JsonProperty("lease_expires_at") String leaseExpiresAt) {}

    /** {@code POST /jobs/{id}/heartbeat}. */
    public record HeartbeatRequest(String account, @JsonProperty("lease_number") long leaseNumber) {}

    public record HeartbeatReply(@JsonProperty("lease_expires_at") String leaseExpiresAt) {}

    /**
     * {@code POST /jobs/{id}/report}. {@code outcome} is succeeded, permanent, try_again or
     * release; {@code result} goes with succeeded, {@code reason} with permanent and try_again.
     */
    public record ReportRequest(
            String account,
            @JsonProperty("lease_number") long leaseNumber,
            String outcome,
            String result,
            String reason) {}

    public record ReportReply(String status) {}
}
