package dev.conveyor.internal.job.usecases.submitjob;

import java.util.Optional;

/**
 * What the customer sent, already parsed from HTTP.
 *
 * @param payload compact JSON text, or empty if the customer sent none
 */
public record SubmitJobCommand(
        String account,
        Optional<String> idempotencyKey,
        String function,
        String type,
        Optional<String> payload) {
}
