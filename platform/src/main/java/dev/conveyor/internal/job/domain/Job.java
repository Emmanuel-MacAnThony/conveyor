package dev.conveyor.internal.job.domain;

import java.time.Instant;
import java.util.Optional;

/**
 * One unit of work a customer asked us to run.
 *
 * <p>The idempotency key lives on the job itself, not in a separate table, so the job and
 * its key are saved in one write. Two writes could crash in between, leaving a job without
 * its key, and the customer's retry would then create a duplicate (decision 6).
 *
 * @param payload the customer's input as compact JSON text. Plain text keeps this record
 *                free of any JSON library; the REST layer does the parsing.
 * @param run     how many times the customer has started this job (1, then +1 per re-run).
 *                Part of the webhook event id, so a re-run's result isn't mistaken for a
 *                repeat of the earlier one (decision 20).
 */
public record Job(
        JobId id,
        String account,
        Optional<String> idempotencyKey,
        String function,
        String type,
        String payload,
        JobStatus status,
        int attempts,
        int maxAttempts,
        long leaseNumber,
        int run,
        Instant createdAt) {

    /** A brand-new job, waiting for its first run. */
    public static Job queued(JobId id, String account, Optional<String> idempotencyKey,
                             String function, String type, String payload,
                             int maxAttempts, Instant createdAt) {
        return new Job(id, account, idempotencyKey, function, type, payload,
                JobStatus.QUEUED, 0, maxAttempts, 0, 1, createdAt);
    }

    /**
     * True when {@code other} asks for the same work as this job. Used when a key is
     * already taken, to tell a genuine retry from a key reused for different work.
     *
     * <p>Only what the customer sent counts. Id, status and times differ between the
     * original and its retry by design, so comparing whole jobs would never match.
     */
    public boolean sameRequestAs(Job other) {
        return function.equals(other.function)
                && type.equals(other.type)
                && payload.equals(other.payload);
    }
}
