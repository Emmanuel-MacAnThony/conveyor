package dev.conveyor.internal.api.rest.queue;

import dev.conveyor.internal.job.domain.JobId;
import dev.conveyor.internal.job.usecases.heartbeat.Heartbeat;
import dev.conveyor.internal.job.usecases.heartbeat.HeartbeatCommand;
import dev.conveyor.internal.job.usecases.heartbeat.HeartbeatError.LeaseLost;
import dev.conveyor.internal.job.usecases.heartbeat.HeartbeatError.StoreUnavailable;
import dev.conveyor.pkg.Result.Err;
import dev.conveyor.pkg.Result.Ok;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Optional;

/** {@code POST /jobs/{id}/heartbeat}: the agent holding a job keeps its lease alive. */
@RestController
class HeartbeatController {

    private final Heartbeat heartbeat;

    HeartbeatController(Heartbeat heartbeat) {
        this.heartbeat = heartbeat;
    }

    @PostMapping("/jobs/{id}/heartbeat")
    ResponseEntity<?> beat(@PathVariable("id") String id, @RequestBody QueueWire.HeartbeatRequest request) {
        Optional<JobId> jobId = JobId.parse(id);
        if (jobId.isEmpty()) {
            return QueueReplies.leaseLost("no such job");     // the same answer as an unknown id
        }
        return switch (heartbeat.beat(new HeartbeatCommand(request.account(), jobId.get(), request.leaseNumber()))) {
            case Ok(Instant expiresAt) -> ResponseEntity.ok(new QueueWire.HeartbeatReply(expiresAt.toString()));
            case Err(LeaseLost lost) -> QueueReplies.leaseLost(lost.reason());
            case Err(StoreUnavailable unavailable) -> QueueReplies.storeUnavailable(unavailable.reason());
        };
    }
}
