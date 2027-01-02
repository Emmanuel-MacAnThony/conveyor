package dev.conveyor.internal.api.rest.queue;

import dev.conveyor.internal.job.usecases.enqueuejob.EnqueueCommand;
import dev.conveyor.internal.job.usecases.enqueuejob.EnqueueError.KeyReused;
import dev.conveyor.internal.job.usecases.enqueuejob.EnqueueError.StoreUnavailable;
import dev.conveyor.internal.job.usecases.enqueuejob.EnqueueJob;
import dev.conveyor.internal.job.usecases.enqueuejob.Enqueued.Created;
import dev.conveyor.internal.job.usecases.enqueuejob.Enqueued.Existing;
import dev.conveyor.pkg.Result.Err;
import dev.conveyor.pkg.Result.Ok;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Optional;

/** {@code POST /jobs} on the queue: the api hands over a checked job to store. */
@RestController
class EnqueueJobController {

    private final EnqueueJob enqueueJob;

    EnqueueJobController(EnqueueJob enqueueJob) {
        this.enqueueJob = enqueueJob;
    }

    @PostMapping("/jobs")
    ResponseEntity<?> enqueue(@RequestBody QueueWire.NewJob request) {
        EnqueueCommand command = new EnqueueCommand(request.account(), Optional.ofNullable(request.idempotencyKey()),
                request.function(), request.type(), Optional.ofNullable(request.payload()));

        return switch (enqueueJob.enqueue(command)) {
            // 201 vs 200 tells the api whether anything new was stored. The customer sees 202 for both.
            case Ok(Created created) ->
                    ResponseEntity.status(HttpStatus.CREATED).body(new QueueWire.JobIdReply(created.id().value()));
            case Ok(Existing existing) -> ResponseEntity.ok(new QueueWire.JobIdReply(existing.id().value()));
            case Err(KeyReused _) -> QueueReplies.error(HttpStatus.CONFLICT, "key_reused",
                    "this idempotency key already belongs to a different request");
            case Err(StoreUnavailable unavailable) -> QueueReplies.storeUnavailable(unavailable.reason());
        };
    }
}
