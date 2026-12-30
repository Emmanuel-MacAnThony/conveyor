package dev.conveyor.apps.api;

import dev.conveyor.internal.job.infra.InMemoryJobStore;
import dev.conveyor.internal.job.usecases.getjob.GetJob;
import dev.conveyor.internal.job.usecases.submitjob.SubmitJob;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/**
 * Builds the api role's objects and plugs them together. This is the only place that knows
 * SubmitJob's store is the in-memory one; swapping it for the disk log in ch 6 is a change
 * here and nowhere else.
 *
 * <p>Use cases are plain Java with no Spring annotations (the ArchUnit rule), so they're
 * created here with {@code new} instead of being found by scanning.
 */
@Configuration
class ApiWiring {

    @Bean
    InMemoryJobStore jobStore() {
        // Shard 0, generation 1: a single in-memory shard until real shards exist (ch 6/10).
        return new InMemoryJobStore(0, 1);
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    SubmitJob submitJob(InMemoryJobStore jobStore, Clock clock) {
        return new SubmitJob(jobStore, clock);
    }

    // Same store object as SubmitJob, so a job submitted is a job you can read back.
    @Bean
    GetJob getJob(InMemoryJobStore jobStore) {
        return new GetJob(jobStore);
    }
}
