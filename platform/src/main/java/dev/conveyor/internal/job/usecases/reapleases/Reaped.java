package dev.conveyor.internal.job.usecases.reapleases;

/**
 * What one sweep did: how many expired jobs went back in the line, and how many were out of
 * attempts and failed. Counts only, for logs and metrics; a sweep that found nothing is (0, 0).
 */
public record Reaped(int requeued, int failed) {}
