package dev.conveyor.internal.job.usecases.reportjob;

import java.time.Duration;
import java.util.function.DoubleSupplier;

/**
 * How long a job waits after a temporary failure before running again: doubling each time,
 * with jitter so jobs that failed together don't all retry together.
 */
public class Backoff {

    /** The longest first wait. Later waits double: 10 s, 20 s, 40 s, 80 s. */
    public static final Duration FIRST_WAIT = Duration.ofSeconds(10);

    /**
     * Doubling stops here (10 s × 2^16, about 7.5 days), so a job allowed many attempts can't
     * overflow the wait. With the default 5 attempts it never gets close.
     */
    private static final int MAX_DOUBLINGS = 16;

    private final DoubleSupplier jitter;

    /**
     * @param jitter a number from 0 (inclusive) to 1 (exclusive) per call; random in production,
     *               fixed in tests so waits are predictable.
     */
    public Backoff(DoubleSupplier jitter) {
        this.jitter = jitter;
    }

    /** The wait after the {@code attempts}-th attempt failed. */
    public Duration delayAfter(int attempts) {
        long fullMillis = FIRST_WAIT.toMillis() << Math.min(attempts - 1, MAX_DOUBLINGS);
        // Half fixed, half random. The fixed half means no job retries almost at once; the
        // random half spreads out jobs that failed in the same second, so a recovering
        // service isn't hit by all of them again in the same second.
        long half = fullMillis / 2;
        return Duration.ofMillis(half + (long) (half * jitter.getAsDouble()));
    }
}
