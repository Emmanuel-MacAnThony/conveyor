package dev.conveyor.internal.job.usecases.submitjob;

import dev.conveyor.internal.job.usecases.StoreError.Unavailable;
import dev.conveyor.internal.job.usecases.submitjob.Accepted.Created;
import dev.conveyor.internal.job.usecases.submitjob.Accepted.Existing;
import dev.conveyor.internal.job.usecases.submitjob.SubmitError.InvalidRequest;
import dev.conveyor.internal.job.usecases.submitjob.SubmitError.KeyReused;
import dev.conveyor.internal.job.usecases.submitjob.SubmitError.StoreUnavailable;
import dev.conveyor.internal.job.usecases.submitjob.SubmitJobQueue.Answer;
import dev.conveyor.pkg.Result;
import dev.conveyor.pkg.Result.Err;
import dev.conveyor.pkg.Result.Ok;

import java.util.Optional;

/**
 * The api's side of a submit: checks the request, then hands it to the queue, which gives
 * the job its id and stores it. Checking here means a bad request never costs the queue
 * anything, and never uses up a job id.
 */
public class SubmitJob {

    private static final int MAX_KEY_LENGTH = 255;

    private final SubmitJobQueue queue;

    public SubmitJob(SubmitJobQueue queue) {
        this.queue = queue;
    }

    public Result<Accepted, SubmitError> submit(SubmitJobCommand command) {
        Optional<String> problem = validate(command);
        if (problem.isPresent()) {
            return Result.err(new InvalidRequest(problem.get()));
        }

        // Every answer is listed; a new one from the queue stops this compiling.
        return switch (queue.enqueue(command)) {
            case Ok(Answer.Created created) -> Result.ok(new Created(created.id()));
            case Ok(Answer.Existing existing) -> Result.ok(new Existing(existing.id()));
            case Ok(Answer.KeyReused _) -> Result.err(new KeyReused());
            // Queue down or unreachable: to the customer it's the same as a store that's down.
            case Err(Unavailable unavailable) -> Result.err(new StoreUnavailable(unavailable.reason()));
        };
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
