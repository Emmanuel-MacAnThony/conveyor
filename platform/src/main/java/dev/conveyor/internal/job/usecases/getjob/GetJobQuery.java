package dev.conveyor.internal.job.usecases.getjob;

/**
 * A request to read one job.
 *
 * @param account who is asking. A job is only shown to the account that submitted it.
 * @param rawId   the id exactly as it came in the URL, unchecked. GetJob checks its shape,
 *                so every caller (REST now, maybe gRPC later) gets the same 400 rules.
 */
public record GetJobQuery(String account, String rawId) {
}
