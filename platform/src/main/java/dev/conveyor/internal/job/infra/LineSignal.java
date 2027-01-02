package dev.conveyor.internal.job.infra;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * A counter for one line that waiting claimers can sleep on. Every id added to the line
 * bumps it and wakes them. It only says "look again"; poll() still decides who gets a job.
 *
 * <p>A counter, not a plain "wake up" call: a claimer reads it before looking in the line,
 * and only sleeps if it hasn't moved since. A wake-up sent between "looked, empty" and
 * "started sleeping" is therefore never missed.
 *
 * <p>{@code synchronized} is fine on virtual threads since Java 24: a waiting virtual thread
 * no longer holds on to its carrier thread.
 */
final class LineSignal {

    private long version;     // guarded by this

    /** The current count. Read before trying to claim. */
    synchronized long current() {
        return version;
    }

    /** An id was added: count up and wake everyone waiting. */
    synchronized void bump() {
        version++;
        notifyAll();
    }

    /**
     * Sleeps until the count is no longer {@code seen}, or {@code maxWait} passes. Returns at
     * once if it has already moved. On interrupt, returns early with the flag set again.
     */
    synchronized void awaitChange(long seen, Duration maxWait) {
        long deadline = System.nanoTime() + maxWait.toNanos();
        try {
            // A loop, because wait() can wake for no reason (a "spurious wake-up").
            while (version == seen) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return;
                }
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            }
        } catch (InterruptedException e) {
            // Re-set the flag so the caller sees it and stops waiting (e.g. on shutdown).
            Thread.currentThread().interrupt();
        }
    }
}
