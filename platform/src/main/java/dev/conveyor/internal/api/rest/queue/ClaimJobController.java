package dev.conveyor.internal.api.rest.queue;

import dev.conveyor.internal.job.domain.Job;
import dev.conveyor.internal.job.usecases.claimjob.ClaimError.StoreUnavailable;
import dev.conveyor.internal.job.usecases.claimjob.ClaimJob;
import dev.conveyor.internal.job.usecases.claimjob.ClaimJobQuery;
import dev.conveyor.pkg.Result.Err;
import dev.conveyor.pkg.Result.Ok;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.Optional;

/** {@code POST /claim}: an agent asks for its function's next job, and waits for one. */
@RestController
class ClaimJobController {

    private final ClaimJob claimJob;
    private final Duration claimWait;

    /**
     * @param claimWait how long a claim waits for a job before answering 204. The agent's
     *                  HTTP timeout must be longer, or it gives up before the answer.
     */
    ClaimJobController(ClaimJob claimJob, @Value("${queue.claim-wait:20s}") Duration claimWait) {
        this.claimJob = claimJob;
        this.claimWait = claimWait;
    }

    @PostMapping("/claim")
    ResponseEntity<?> claim(@RequestBody QueueWire.ClaimRequest request) {
        // Blocks this request's (virtual) thread for up to claimWait while the line is empty.
        return switch (claimJob.claimWaiting(new ClaimJobQuery(request.account(), request.function()), claimWait)) {
            case Ok(Optional<Job> job) when job.isPresent() -> ResponseEntity.ok(claimed(job.get()));
            // 204: nothing came within the wait. Not an error; the agent asks again at once.
            case Ok(Optional<Job> none) -> ResponseEntity.noContent().build();
            case Err(StoreUnavailable unavailable) -> QueueReplies.storeUnavailable(unavailable.reason());
        };
    }

    private static QueueWire.ClaimedJob claimed(Job job) {
        return new QueueWire.ClaimedJob(job.id().value(), job.type(), job.payload(), job.attempts(),
                job.leaseNumber(), job.leaseExpiresAt().orElseThrow().toString());
    }
}
