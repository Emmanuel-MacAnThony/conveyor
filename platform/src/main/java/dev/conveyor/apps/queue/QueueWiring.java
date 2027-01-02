package dev.conveyor.apps.queue;

import dev.conveyor.internal.job.infra.InMemoryJobStore;
import dev.conveyor.internal.job.usecases.claimjob.ClaimJob;
import dev.conveyor.internal.job.usecases.enqueuejob.EnqueueJob;
import dev.conveyor.internal.job.usecases.heartbeat.Heartbeat;
import dev.conveyor.internal.job.usecases.reapleases.ReapLeases;
import dev.conveyor.internal.job.usecases.reportjob.Backoff;
import dev.conveyor.internal.job.usecases.reportjob.ReportJob;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Builds the queue's objects and plugs them together. Every use case here shares one store,
 * because the queue is the one place the jobs live. Use cases are plain Java (the ArchUnit
 * rule), so they're created here with {@code new}.
 */
@Configuration
class QueueWiring {

    @Bean
    InMemoryJobStore jobStore() {
        // Shard 0, generation 1: a single in-memory shard until real shards exist.
        return new InMemoryJobStore(0, 1);
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    EnqueueJob enqueueJob(InMemoryJobStore jobStore, Clock clock) {
        return new EnqueueJob(jobStore, clock);
    }

    @Bean
    ClaimJob claimJob(InMemoryJobStore jobStore, Clock clock) {
        return new ClaimJob(jobStore, clock);
    }

    @Bean
    Heartbeat heartbeat(InMemoryJobStore jobStore, Clock clock) {
        return new Heartbeat(jobStore, clock);
    }

    @Bean
    ReportJob reportJob(InMemoryJobStore jobStore, Clock clock) {
        // ThreadLocalRandom, asked fresh on each call: one shared Random would make every
        // request thread queue up on the same lock just to pick a jitter.
        return new ReportJob(jobStore, clock, new Backoff(() -> ThreadLocalRandom.current().nextDouble()));
    }

    @Bean
    ReapLeases reapLeases(InMemoryJobStore jobStore, Clock clock) {
        return new ReapLeases(jobStore, clock);
    }

    @Bean
    Sweeper sweeper(ReapLeases reapLeases, @Value("${queue.sweep-interval:10s}") Duration interval) {
        return new Sweeper(reapLeases, interval);
    }
}
