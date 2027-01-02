package dev.conveyor.internal.job.infra;

import dev.conveyor.apps.queue.RunningQueue;
import dev.conveyor.internal.job.domain.Job;
import dev.conveyor.internal.job.domain.JobId;
import dev.conveyor.internal.job.domain.JobStatus;
import dev.conveyor.internal.job.usecases.StoreError;
import dev.conveyor.internal.job.usecases.StoreError.Unavailable;
import dev.conveyor.internal.job.usecases.submitjob.SubmitJobCommand;
import dev.conveyor.internal.job.usecases.submitjob.SubmitJobQueue.Answer;
import dev.conveyor.pkg.Result;
import dev.conveyor.pkg.Result.Err;
import dev.conveyor.pkg.Result.Ok;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The api's client to the queue, against a real queue app. Proves both sides agree on the
 * JSON: if the queue's replies and the client's parsing drift apart, these fail.
 */
class HttpJobQueueTest {

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    class QueueUp {

        private final HttpJobQueue queue = new HttpJobQueue(RunningQueue.url());

        @Test
        void aNewJobIsCreatedWithAnIdFromTheQueue() {
            assertThat(enqueue(command("order-" + UUID.randomUUID(), "{\"a\":1}")))
                    .isInstanceOf(Answer.Created.class);
        }

        @Test
        void theSameKeyAndRequestAgainIsTheExistingJob() {
            SubmitJobCommand command = command("order-" + UUID.randomUUID(), "{\"a\":1}");
            JobId first = ((Answer.Created) enqueue(command)).id();

            assertThat(enqueue(command)).isEqualTo(new Answer.Existing(first));
        }

        @Test
        void theSameKeyForDifferentWorkIsKeyReused() {
            String key = "order-" + UUID.randomUUID();
            enqueue(command(key, "{\"a\":1}"));

            assertThat(enqueue(command(key, "{\"a\":2}"))).isEqualTo(new Answer.KeyReused());
        }

        // Every field the api's GetJob and GET view need survives the trip.
        @Test
        void aStoredJobReadsBackWithItsFields() {
            String key = "order-" + UUID.randomUUID();
            JobId id = ((Answer.Created) enqueue(command(key, "{\"a\":1}"))).id();

            Job job = get(id).orElseThrow();

            assertThat(job.id()).isEqualTo(id);
            assertThat(job.account()).isEqualTo("demo");
            assertThat(job.idempotencyKey()).contains(key);
            assertThat(job.function()).isEqualTo("payments");
            assertThat(job.type()).isEqualTo("charge_card");
            assertThat(job.payload()).isEqualTo("{\"a\":1}");
            assertThat(job.status()).isEqualTo(JobStatus.QUEUED);
            assertThat(job.maxAttempts()).isEqualTo(5);
            assertThat(job.leaseExpiresAt()).isEmpty();
            assertThat(job.run()).isEqualTo(1);
        }

        @Test
        void anUnknownJobIsEmpty() {
            assertThat(get(new JobId("s0-g1-999999"))).isEmpty();
        }

        private Answer enqueue(SubmitJobCommand command) {
            return switch (queue.enqueue(command)) {
                case Ok(Answer answer) -> answer;
                case Err(StoreError error) -> throw new AssertionError("queue failed: " + error);
            };
        }

        private Optional<Job> get(JobId id) {
            return switch (queue.get(id)) {
                case Ok(Optional<Job> job) -> job;
                case Err(StoreError error) -> throw new AssertionError("queue failed: " + error);
            };
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────
    /** Nothing listens on port 1: every call fails to connect. */
    @Nested
    class QueueDown {

        private final HttpJobQueue queue = new HttpJobQueue("http://localhost:1");

        // Same as a local store that's down: an expected failure, not an exception.
        @Test
        void storingIsUnavailable() {
            assertThat(queue.enqueue(command("k", "{}"))).isInstanceOf(Err.class);
            assertThat(((Err<Answer, StoreError>) queue.enqueue(command("k", "{}"))).error())
                    .isInstanceOf(Unavailable.class);
        }

        @Test
        void readingIsUnavailable() {
            assertThat(queue.get(new JobId("s0-g1-1"))).isInstanceOf(Err.class);
        }
    }

    private static SubmitJobCommand command(String key, String payload) {
        return new SubmitJobCommand("demo", Optional.of(key), "payments", "charge_card", Optional.of(payload));
    }
}
