package dev.conveyor.internal.job.domain;

import java.time.Instant;
import java.util.Optional;

/**
 * One unit of work a customer asked us to run.
 *
 * <p>The idempotency key lives on the job itself, not in a separate table, so the job and
 * its key are saved in one write. Two writes could crash in between, leaving a job without
 * its key, and the customer's retry would then create a duplicate.
 *
 * @param payload the customer's input as compact JSON text. Plain text keeps this record
 *                free of any JSON library; the REST layer does the parsing.
 * @param leaseExpiresAt when the current worker's lease runs out, judged by the queue's
 *                clock. Empty unless LEASED. Heartbeats push it forward; once it passes,
 *                the job is handed to another worker.
 * @param retryAt when a job waiting to retry goes back in the line. Empty unless RETRY_WAIT.
 * @param result  what the handler returned, once SUCCEEDED.
 * @param lastError why the latest attempt failed (the handler's reason), kept through
 *                retries so the customer can see why a job is waiting or failed.
 * @param run     how many times the customer has started this job (1, then +1 per re-run).
 *                Part of the webhook event id, so a re-run's result isn't mistaken for a
 *                repeat of the earlier one.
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
        Optional<Instant> leaseExpiresAt,
        Optional<Instant> retryAt,
        Optional<String> result,
        Optional<String> lastError,
        int run,
        Instant createdAt) {

    /** A brand-new job, waiting for its first run. */
    public static Job queued(JobId id, String account, Optional<String> idempotencyKey,
                             String function, String type, String payload,
                             int maxAttempts, Instant createdAt) {
        return new Job(id, account, idempotencyKey, function, type, payload,
                JobStatus.QUEUED, 0, maxAttempts, 0, Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.empty(), 1, createdAt);
    }

    /**
     * This job, handed to a worker: LEASED, with a new lease number, one more attempt, and
     * a lease that runs out at {@code leaseExpiresAt}.
     */
    public Job claimed(Instant leaseExpiresAt) {
        // Only a QUEUED job can be claimed. Anything else reaching here is our bug (an id
        // in the line whose job isn't waiting), so fail loudly rather than lease it twice.
        if (!status.canMoveTo(JobStatus.LEASED)) {
            throw new IllegalStateException("job " + id + " can't be claimed: it's " + status);
        }
        // The attempt counts now, at claim, not when a failure is reported: a job that
        // crashes its worker every time never gets to report anything, and would
        // otherwise be retried forever. A release (job never ran) gives the attempt back.
        return new Job(id, account, idempotencyKey, function, type, payload,
                JobStatus.LEASED, attempts + 1, maxAttempts,
                leaseNumber + 1, Optional.of(leaseExpiresAt), retryAt, result, lastError, run, createdAt);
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

    /**
     * Why a heartbeat for {@code leaseNumber} arriving at {@code now} must be refused, or
     * empty if it's valid. A lease is dead the moment its expiry passes, whether or not the
     * reaper has taken the job back yet, so every part of the queue agrees on who owns it.
     */
    public Optional<String> leaseProblem(long leaseNumber, Instant now) {
        if (status != JobStatus.LEASED) {
            return Optional.of("job is " + status + ", not leased");
        }
        // A newer claim replaced this lease: the caller is a worker that froze, lost the
        // job, and woke up while someone else runs it.
        if (leaseNumber != this.leaseNumber) {
            return Optional.of("lease " + leaseNumber + " is not the current lease (" + this.leaseNumber + ")");
        }
        // The same rule the reaper uses, so a job is never both alive to a heartbeat and
        // expired to the reaper.
        if (leaseExpired(now)) {
            return Optional.of("lease expired at " + leaseExpiresAt.orElseThrow());
        }
        return Optional.empty();
    }

    /** This job with its lease pushed out to {@code expiresAt}. Nothing else changes. */
    public Job leaseExtendedTo(Instant expiresAt) {
        // Callers check leaseProblem first; extending a job nobody holds would be our bug.
        if (status != JobStatus.LEASED) {
            throw new IllegalStateException("job " + id + " can't have its lease extended: it's " + status);
        }
        // Attempts and lease number stay put: a heartbeat is the same worker, same attempt.
        return new Job(id, account, idempotencyKey, function, type, payload,
                status, attempts, maxAttempts, leaseNumber, Optional.of(expiresAt),
                retryAt, result, lastError, run, createdAt);
    }

    /**
     * True when this job is LEASED and its lease has run out by {@code now}. Same rule as
     * {@link #leaseProblem}: at the expiry instant itself the lease is already over.
     */
    public boolean leaseExpired(Instant now) {
        // Strictly before counts as alive: at the expiry instant itself the lease is over,
        // so a heartbeat and the reaper can never both win the same instant.
        return status == JobStatus.LEASED && !now.isBefore(leaseExpiresAt.orElseThrow());
    }

    /**
     * This job, taken back from a worker whose lease ran out: QUEUED again if it has attempts
     * left, FAILED if not.
     */
    public Job reaped() {
        if (status != JobStatus.LEASED) {
            throw new IllegalStateException("job " + id + " can't be reaped: it's " + status);
        }
        // Attempts stay as they are: the attempt was counted at claim, and the worker died
        // on it. So a job that kills every worker runs out of attempts and stops here.
        // The lease number stays too; the next claim bumps it, voiding the dead worker's.
        JobStatus next = attempts < maxAttempts ? JobStatus.QUEUED : JobStatus.FAILED;
        return new Job(id, account, idempotencyKey, function, type, payload,
                next, attempts, maxAttempts, leaseNumber, Optional.empty(),
                retryAt, result, lastError, run, createdAt);
    }

    /** The handler finished: SUCCEEDED, with what it returned. */
    public Job succeeded(String result) {
        requireStatus(JobStatus.LEASED, "succeed");
        return new Job(id, account, idempotencyKey, function, type, payload,
                JobStatus.SUCCEEDED, attempts, maxAttempts, leaseNumber, Optional.empty(),
                Optional.empty(), Optional.of(result), lastError, run, createdAt);
    }

    /** The handler said this will never work: FAILED, with its reason. */
    public Job failed(String reason) {
        requireStatus(JobStatus.LEASED, "fail");
        return new Job(id, account, idempotencyKey, function, type, payload,
                JobStatus.FAILED, attempts, maxAttempts, leaseNumber, Optional.empty(),
                Optional.empty(), result, Optional.of(reason), run, createdAt);
    }

    /**
     * The handler hit a temporary failure: RETRY_WAIT until {@code retryAt} if there are
     * attempts left, FAILED if this was the last one.
     */
    public Job retryLater(String reason, Instant retryAt) {
        requireStatus(JobStatus.LEASED, "retry");
        // Attempts were counted at claim, so this one is already used up. None left means
        // there's nothing to wait for: fail now rather than wait and then fail.
        if (attempts >= maxAttempts) {
            return failed(reason);
        }
        return new Job(id, account, idempotencyKey, function, type, payload,
                JobStatus.RETRY_WAIT, attempts, maxAttempts, leaseNumber, Optional.empty(),
                Optional.of(retryAt), result, Optional.of(reason), run, createdAt);
    }

    /** The worker never ran the job: QUEUED again, with the attempt given back. */
    public Job released() {
        requireStatus(JobStatus.LEASED, "be released");
        // The attempt was taken at claim; the job never ran, so it shouldn't count against it.
        // The lease number stays: the next claim bumps it, voiding this worker's lease.
        return new Job(id, account, idempotencyKey, function, type, payload,
                JobStatus.QUEUED, attempts - 1, maxAttempts, leaseNumber, Optional.empty(),
                retryAt, result, lastError, run, createdAt);
    }

    /** True when this job is waiting to retry and its time has come by {@code now}. */
    public boolean retryDue(Instant now) {
        // Due at the retry time itself, the same "not before" rule as lease expiry.
        return status == JobStatus.RETRY_WAIT && !now.isBefore(retryAt.orElseThrow());
    }

    /** This job's wait is over: QUEUED, ready to be claimed again. */
    public Job requeued() {
        requireStatus(JobStatus.RETRY_WAIT, "be requeued");
        // lastError stays, so the customer can see why the job is on another attempt.
        return new Job(id, account, idempotencyKey, function, type, payload,
                JobStatus.QUEUED, attempts, maxAttempts, leaseNumber, Optional.empty(),
                Optional.empty(), result, lastError, run, createdAt);
    }

    /**
     * Fails loudly on a move from the wrong status. The store checks the lease before any of
     * these run, so reaching here in the wrong status is our bug, not the worker's.
     */
    private void requireStatus(JobStatus expected, String action) {
        if (status != expected) {
            throw new IllegalStateException("job " + id + " can't " + action + ": it's " + status);
        }
    }
}
