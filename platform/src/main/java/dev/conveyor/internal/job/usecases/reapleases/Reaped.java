package dev.conveyor.internal.job.usecases.reapleases;

/**
 * What one sweep did, as counts for logs and metrics; a sweep that found nothing is (0, 0, 0).
 *
 * @param requeued expired leases put back in the line (a worker died or went silent)
 * @param failed   expired leases that were on their last attempt
 * @param retried  jobs whose retry wait was over, put back in the line
 */
public record Reaped(int requeued, int failed, int retried) {}
