package dev.conveyor.internal.job.usecases.claimjob;

/**
 * A worker asking for its next job.
 *
 * @param account  whose function the worker runs. Part of the key: two customers may both
 *                 have a function called "hash", and must never get each other's jobs.
 * @param function which function the worker runs
 */
public record ClaimJobQuery(String account, String function) {
}
