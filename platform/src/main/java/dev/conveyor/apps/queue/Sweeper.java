package dev.conveyor.apps.queue;

import dev.conveyor.internal.job.usecases.reapleases.ReapError.StoreUnavailable;
import dev.conveyor.internal.job.usecases.reapleases.ReapLeases;
import dev.conveyor.internal.job.usecases.reapleases.Reaped;
import dev.conveyor.pkg.Result.Err;
import dev.conveyor.pkg.Result.Ok;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

import java.time.Duration;

/**
 * Runs the sweep every {@code interval} on its own thread, for as long as the queue runs:
 * takes back expired leases and puts due retries back in their lines. It lives in the queue
 * because the sweep needs the jobs, and the jobs are in this process's memory.
 */
class Sweeper implements SmartLifecycle {

    private static final Logger LOG = LoggerFactory.getLogger(Sweeper.class);

    private final ReapLeases reapLeases;
    private final Duration interval;
    private volatile Thread thread;

    Sweeper(ReapLeases reapLeases, Duration interval) {
        this.reapLeases = reapLeases;
        this.interval = interval;
    }

    @Override
    public void start() {
        // A virtual thread is enough: it spends nearly all its time asleep. Virtual threads
        // are daemon threads, which is fine: the web server is what keeps the queue alive.
        thread = Thread.ofVirtual().name("sweeper").start(this::run);
    }

    private void run() {
        while (!Thread.currentThread().isInterrupted()) {
            sweepOnce();
            try {
                Thread.sleep(interval);
            } catch (InterruptedException e) {
                return;     // stop() woke us: the queue is shutting down
            }
        }
    }

    private void sweepOnce() {
        try {
            switch (reapLeases.reap()) {
                case Ok(Reaped reaped) when reaped.requeued() + reaped.failed() + reaped.retried() > 0 ->
                        LOG.info("sweep: {} expired leases requeued, {} failed (no attempts left), {} retries due",
                                reaped.requeued(), reaped.failed(), reaped.retried());
                case Ok(Reaped quiet) -> { }     // nothing to do is the normal case; don't log it
                case Err(StoreUnavailable unavailable) ->
                        LOG.warn("sweep skipped, store unavailable: {}", unavailable.reason());
            }
        } catch (RuntimeException e) {
            // A bug in one sweep must not end the loop; every job's safety net depends on it.
            LOG.error("sweep failed; trying again next time", e);
        }
    }

    @Override
    public void stop() {
        Thread running = thread;
        if (running == null) {
            return;
        }
        running.interrupt();
        try {
            running.join(Duration.ofSeconds(5));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        Thread running = thread;
        return running != null && running.isAlive();
    }
}
