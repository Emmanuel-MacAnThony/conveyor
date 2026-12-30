package dev.conveyor.internal.job.usecases.submitjob;

import dev.conveyor.internal.job.domain.Job;
import dev.conveyor.internal.job.usecases.submitjob.Accepted.Created;
import dev.conveyor.internal.job.usecases.submitjob.Accepted.Existing;
import dev.conveyor.internal.job.usecases.submitjob.SubmitError.InvalidRequest;
import dev.conveyor.internal.job.usecases.submitjob.SubmitError.KeyReused;
import dev.conveyor.internal.job.usecases.submitjob.SubmitError.StoreUnavailable;
import dev.conveyor.internal.job.usecases.submitjob.SubmitJobStore.InsertResult.Duplicate;
import dev.conveyor.internal.job.usecases.submitjob.SubmitJobStore.InsertResult.Inserted;
import dev.conveyor.internal.job.usecases.submitjob.SubmitJobStore.StoreError.Unavailable;
import dev.conveyor.pkg.Result;
import dev.conveyor.pkg.Result.Err;
import dev.conveyor.pkg.Result.Ok;

import java.time.Clock;
import java.util.Optional;

/**
 * Takes a job in: validates it, builds it, and saves it unless its key is already taken.
 *
 * <p>The atomic "is this key taken?" check belongs to the store, not here. This class only
 * decides what a taken key means: the same request again is a retry, anything else is a
 * reused key.
 *
 * <p>The clock is passed in so tests can fix the time instead of racing the real one.
 */
public class SubmitJob {

    /** Until functions exist (ch 3–4), every job gets this. Later it's copied from the function. */
    static final int DEFAULT_MAX_ATTEMPTS = 5;

    private static final int MAX_KEY_LENGTH = 255;
    private static final String NO_PAYLOAD = "{}";

    private final SubmitJobStore store;
    private final Clock clock;

    public SubmitJob(SubmitJobStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    public Result<Accepted, SubmitError> submit(SubmitJobCommand command) {
        // Validate before touching the store, so a bad request never uses up a job id.
        Optional<String> problem = validate(command);
        if (problem.isPresent()) {
            return Result.err(new InvalidRequest(problem.get()));
        }

        Job job = Job.queued(store.nextId(), command.account(), command.idempotencyKey(),
                command.function(), command.type(), command.payload().orElse(NO_PAYLOAD),
                DEFAULT_MAX_ATTEMPTS, clock.instant());

        // Every store outcome is listed; a new one added to the store stops this compiling.
        return switch (store.insert(job)) {
            case Ok(Inserted _) -> Result.ok(new Created(job.id()));
            case Ok(Duplicate duplicate) -> retryOrReused(duplicate.existing(), job);
            case Err(Unavailable unavailable) -> Result.err(new StoreUnavailable(unavailable.reason()));
        };
    }

    private static Result<Accepted, SubmitError> retryOrReused(Job existing, Job attempt) {
        if (existing.sameRequestAs(attempt)) {
            return Result.ok(new Existing(existing.id()));
        }
        return Result.err(new KeyReused());
    }

    private static Optional<String> validate(SubmitJobCommand command) {
        if (isBlank(command.function())) {
            return Optional.of("function is required");
        }
        if (isBlank(command.type())) {
            return Optional.of("type is required");
        }
        if (command.idempotencyKey().isPresent() && !isValidKey(command.idempotencyKey().get())) {
            return Optional.of("Idempotency-Key must be 1–" + MAX_KEY_LENGTH + " printable ASCII characters");
        }
        return Optional.empty();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /**
     * Printable ASCII only. The key goes into logs, headers and the shard's index; a tab or
     * a non-ASCII look-alike character would make two keys that print the same but don't match.
     */
    private static boolean isValidKey(String key) {
        return !key.isEmpty()
                && key.length() <= MAX_KEY_LENGTH
                && key.chars().allMatch(c -> c >= 0x20 && c <= 0x7E);
    }
}
