package dev.conveyor.internal.api.rest.queue;

import dev.conveyor.internal.api.rest.common.ApiError;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/** The queue's error replies, in one shape. */
final class QueueReplies {

    private QueueReplies() {
    }

    static ResponseEntity<ApiError> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(new ApiError(code, message));
    }

    /**
     * 409 "you don't own this job any more". The agent must stop: drop the result, stop
     * heartbeating, and not retry. Another worker has the job, or it already finished.
     */
    static ResponseEntity<ApiError> leaseLost(String reason) {
        return error(HttpStatus.CONFLICT, "lease_lost", reason);
    }

    /**
     * 503: try again shortly. Unlike the customer-facing api, the reason is included: the
     * callers are our own api and agents, and it helps whoever reads their logs.
     */
    static ResponseEntity<ApiError> storeUnavailable(String reason) {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "store_unavailable", reason);
    }
}
