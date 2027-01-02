package dev.conveyor.internal.job.usecases.enqueuejob;

import dev.conveyor.internal.job.domain.Job;
import dev.conveyor.internal.job.usecases.StoreError.Unavailable;
import dev.conveyor.internal.job.usecases.enqueuejob.EnqueueError.KeyReused;
import dev.conveyor.internal.job.usecases.enqueuejob.EnqueueError.StoreUnavailable;
import dev.conveyor.internal.job.usecases.enqueuejob.EnqueueJobStore.InsertResult.Duplicate;
import dev.conveyor.internal.job.usecases.enqueuejob.EnqueueJobStore.InsertResult.Inserted;
import dev.conveyor.internal.job.usecases.enqueuejob.Enqueued.Created;
import dev.conveyor.internal.job.usecases.enqueuejob.Enqueued.Existing;
import dev.conveyor.pkg.Result;
import dev.conveyor.pkg.Result.Err;
import dev.conveyor.pkg.Result.Ok;

import java.time.Clock;

/**
 * The queue's side of a submit: gives the job its id, stores it unless its key is taken, and
 * puts it in its line. The api has already checked the request.
 *
 * <p>The atomic "is this key taken?" check belongs to the store. This class only decides what
 * a taken key means: the same request again is a retry, anything else is a reused key.
 */
public class EnqueueJob {

    /** Until functions can be registered, every job gets this. Later it's copied from the function. */
    static final int DEFAULT_MAX_ATTEMPTS = 5;

    private static final String NO_PAYLOAD = "{}";

    private final EnqueueJobStore store;
    private final Clock clock;

    public EnqueueJob(EnqueueJobStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    public Result<Enqueued, EnqueueError> enqueue(EnqueueCommand command) {
        // The queue's clock sets created_at, like every other time on the job.
        Job job = Job.queued(store.nextId(), command.account(), command.idempotencyKey(),
                command.function(), command.type(), command.payload().orElse(NO_PAYLOAD),
                DEFAULT_MAX_ATTEMPTS, clock.instant());

        // Every store outcome is listed; a new one added to the store stops this compiling.
        return switch (store.insert(job)) {
            case Ok(Inserted _) -> Result.ok(new Created(job.id()));
            case Ok(Duplicate duplicate) -> existingOrReused(duplicate.existing(), job);
            case Err(Unavailable unavailable) -> Result.err(new StoreUnavailable(unavailable.reason()));
        };
    }

    private static Result<Enqueued, EnqueueError> existingOrReused(Job existing, Job attempt) {
        if (existing.sameRequestAs(attempt)) {
            return Result.ok(new Existing(existing.id()));
        }
        return Result.err(new KeyReused());
    }
}
