package dev.conveyor.apps.api;

import dev.conveyor.internal.job.infra.HttpJobQueue;
import dev.conveyor.internal.job.usecases.getjob.GetJob;
import dev.conveyor.internal.job.usecases.submitjob.SubmitJob;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Builds the api role's objects and plugs them together. The api holds no jobs: this is the
 * only place that knows SubmitJob and GetJob reach the queue over HTTP.
 *
 * <p>Use cases are plain Java with no Spring annotations (the ArchUnit rule), so they're
 * created here with {@code new} instead of being found by scanning.
 */
@Configuration
class ApiWiring {

    /**
     * @param queueUrl where the queue listens: {@code QUEUE_URL} in the environment. In the
     *                 cluster that's the queue's Service address.
     */
    @Bean
    HttpJobQueue jobQueue(@Value("${queue.url:http://localhost:8081}") String queueUrl) {
        return new HttpJobQueue(queueUrl);
    }

    @Bean
    SubmitJob submitJob(HttpJobQueue jobQueue) {
        return new SubmitJob(jobQueue);
    }

    @Bean
    GetJob getJob(HttpJobQueue jobQueue) {
        return new GetJob(jobQueue);
    }
}
