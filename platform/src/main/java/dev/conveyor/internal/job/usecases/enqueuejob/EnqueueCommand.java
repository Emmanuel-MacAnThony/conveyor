package dev.conveyor.internal.job.usecases.enqueuejob;

import java.util.Optional;

/**
 * A job the api has already checked, arriving at the queue to be stored.
 *
 * @param payload compact JSON text, or empty if the customer sent none
 */
public record EnqueueCommand(
        String account,
        Optional<String> idempotencyKey,
        String function,
        String type,
        Optional<String> payload) {
}
