package dev.conveyor.internal.job.usecases.enqueuejob;

import dev.conveyor.internal.job.domain.Job;
import dev.conveyor.internal.job.domain.JobId;
import dev.conveyor.internal.job.domain.JobStatus;
import dev.conveyor.internal.job.infra.InMemoryJobStore;
import dev.conveyor.internal.job.usecases.StoreError;
import dev.conveyor.internal.job.usecases.StoreError.Unavailable;
import dev.conveyor.internal.job.usecases.enqueuejob.EnqueueError.KeyReused;
import dev.conveyor.internal.job.usecases.enqueuejob.EnqueueError.StoreUnavailable;
import dev.conveyor.internal.job.usecases.enqueuejob.EnqueueJobStore.InsertResult;
import dev.conveyor.internal.job.usecases.enqueuejob.EnqueueJobStore.InsertResult.Duplicate;
import dev.conveyor.internal.job.usecases.enqueuejob.EnqueueJobStore.InsertResult.Inserted;
import dev.conveyor.internal.job.usecases.enqueuejob.Enqueued.Created;
import dev.conveyor.internal.job.usecases.enqueuejob.Enqueued.Existing;
import dev.conveyor.pkg.Result;
import dev.conveyor.pkg.Result.Err;
import dev.conveyor.pkg.Result.Ok;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Every test for "the queue stores a new job", in one place:
 * <ul>
 *   <li>{@link Logic}: what EnqueueJob decides (id, start values, what a taken key means).
 *       The store is mocked.</li>
 *   <li>{@link Store}: the guarantees Logic takes on trust (atomic key check, unique ids),
 *       proven against the real in-memory store. The disk store must pass these too.</li>
 * </ul>
 * The request checks happen before this, in the api: see SubmitJobTest.
 */
class EnqueueJobTest {

    private static final Instant NOW = Instant.parse("2026-12-30T10:00:00Z");

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    @ExtendWith(MockitoExtension.class)
    class Logic {

        private static final JobId NEW_ID = new JobId("s0-g1-7");
        private static final JobId ORIGINAL_ID = new JobId("s0-g1-1");

        @Mock
        private EnqueueJobStore store;

        private EnqueueJob enqueueJob;

        @BeforeEach
        void setUp() {
            enqueueJob = new EnqueueJob(store, Clock.fixed(NOW, ZoneOffset.UTC));
            when(store.nextId()).thenReturn(NEW_ID);
        }

        @Nested
        class NewJob {

            // The queue assigns the id and the start values; the api only checked the request.
            @Test
            void isSavedQueuedWithFreshCounters() {
                when(store.insert(any())).thenReturn(inserted());

                Result<Enqueued, EnqueueError> result = enqueueJob.enqueue(command(Optional.of("order-42"), "payments", "charge_card", "{\"amount\":50}"));

                assertThat(result).isEqualTo(Result.ok(new Created(NEW_ID)));
                Job saved = savedJob();
                assertThat(saved.id()).isEqualTo(NEW_ID);
                assertThat(saved.account()).isEqualTo("demo");
                assertThat(saved.idempotencyKey()).contains("order-42");
                assertThat(saved.function()).isEqualTo("payments");
                assertThat(saved.type()).isEqualTo("charge_card");
                assertThat(saved.payload()).isEqualTo("{\"amount\":50}");
                assertThat(saved.status()).isEqualTo(JobStatus.QUEUED);
                assertThat(saved.attempts()).isZero();
                assertThat(saved.leaseNumber()).isZero();
                assertThat(saved.run()).isEqualTo(1);
                assertThat(saved.maxAttempts()).isEqualTo(5);
                assertThat(saved.createdAt()).isEqualTo(NOW);
            }

            @Test
            void withoutKeyIsSavedWithoutKey() {
                when(store.insert(any())).thenReturn(inserted());

                Result<Enqueued, EnqueueError> result = enqueueJob.enqueue(command(Optional.empty(), "payments", "charge_card", "{}"));

                assertThat(result).isEqualTo(Result.ok(new Created(NEW_ID)));
                assertThat(savedJob().idempotencyKey()).isEmpty();
            }

            @Test
            void withoutPayloadIsSavedWithEmptyObject() {
                when(store.insert(any())).thenReturn(inserted());

                enqueueJob.enqueue(new EnqueueCommand("demo", Optional.empty(), "payments", "charge_card", Optional.empty()));

                assertThat(savedJob().payload()).isEqualTo("{}");
            }
        }

        @Nested
        class RepeatedKey {

            @BeforeEach
            void keyAlreadyTaken() {
                when(store.insert(any())).thenReturn(Result.ok(new Duplicate(
                        originalJob("payments", "charge_card", "{\"amount\":50}"))));
            }

            @Test
            void withSameRequestReturnsTheOriginalJob() {
                assertThat(enqueueJob.enqueue(command(Optional.of("order-42"), "payments", "charge_card", "{\"amount\":50}")))
                        .isEqualTo(Result.ok(new Existing(ORIGINAL_ID)));
            }

            @Test
            void withDifferentPayloadIsRejected() {
                assertThat(enqueueJob.enqueue(command(Optional.of("order-42"), "payments", "charge_card", "{\"amount\":900}")))
                        .isEqualTo(Result.err(new KeyReused()));
            }

            @Test
            void withDifferentTypeIsRejected() {
                assertThat(enqueueJob.enqueue(command(Optional.of("order-42"), "payments", "refund", "{\"amount\":50}")))
                        .isEqualTo(Result.err(new KeyReused()));
            }

            @Test
            void withDifferentFunctionIsRejected() {
                assertThat(enqueueJob.enqueue(command(Optional.of("order-42"), "billing", "charge_card", "{\"amount\":50}")))
                        .isEqualTo(Result.err(new KeyReused()));
            }
        }

        // The store can fail (disk error, shard down). That is an expected outcome, so it
        // comes back as a value the caller must handle, not as an exception.
        @Test
        void storeUnavailableIsReportedWithItsReason() {
            when(store.insert(any())).thenReturn(Result.err(new Unavailable("disk full")));

            assertThat(enqueueJob.enqueue(command(Optional.of("order-42"), "payments", "charge_card", "{}")))
                    .isEqualTo(Result.err(new StoreUnavailable("disk full")));
        }

        private static Result<InsertResult, StoreError> inserted() {
            return Result.ok(new Inserted());
        }

        private Job savedJob() {
            ArgumentCaptor<Job> captor = ArgumentCaptor.forClass(Job.class);
            verify(store).insert(captor.capture());
            return captor.getValue();
        }

        private static EnqueueCommand command(Optional<String> key, String function, String type, String payload) {
            return new EnqueueCommand("demo", key, function, type, Optional.of(payload));
        }

        /** Built with the record constructor, so these tests don't depend on Job.queued. */
        private static Job originalJob(String function, String type, String payload) {
            return new Job(ORIGINAL_ID, "demo", Optional.of("order-42"), function, type, payload,
                    JobStatus.QUEUED, 0, 5, 0, Optional.empty(),
                    Optional.empty(), Optional.empty(), Optional.empty(), 1, NOW.minusSeconds(60));
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    class Store {

        private static final int THREADS = 50;

        private InMemoryJobStore store;

        @BeforeEach
        void setUp() {
            store = new InMemoryJobStore(0, 1);
        }

        @Nested
        class SaveAndRead {

            @Test
            void savedJobCanBeReadBack() {
                Job job = job(store.nextId(), "acme", Optional.of("order-42"));

                assertThat(store.insert(job)).isEqualTo(Result.ok(new Inserted()));
                assertThat(stored(job.id())).contains(job);
            }

            @Test
            void unknownIdIsEmpty() {
                assertThat(stored(new JobId("s0-g1-999"))).isEmpty();
            }
        }

        @Nested
        class Keys {

            @Test
            void sameAccountAndKeyTwiceKeepsOnlyTheFirstJob() {
                Job first = job(store.nextId(), "acme", Optional.of("order-42"));
                Job second = job(store.nextId(), "acme", Optional.of("order-42"));

                store.insert(first);
                Result<InsertResult, StoreError> result = store.insert(second);

                assertThat(result).isEqualTo(Result.ok(new Duplicate(first)));
                assertThat(stored(second.id())).isEmpty();
            }

            // Keys are scoped per account: acme's order-42 says nothing about bolt's.
            @Test
            void sameKeyFromDifferentAccountsIsTwoJobs() {
                assertThat(store.insert(job(store.nextId(), "acme", Optional.of("order-42")))).isEqualTo(Result.ok(new Inserted()));
                assertThat(store.insert(job(store.nextId(), "bolt", Optional.of("order-42")))).isEqualTo(Result.ok(new Inserted()));
            }

            @Test
            void jobsWithoutKeyAreNeverDuplicates() {
                assertThat(store.insert(job(store.nextId(), "acme", Optional.empty()))).isEqualTo(Result.ok(new Inserted()));
                assertThat(store.insert(job(store.nextId(), "acme", Optional.empty()))).isEqualTo(Result.ok(new Inserted()));
            }
        }

        @Nested
        class Ids {

            @Test
            void countUpWithinShardAndGeneration() {
                assertThat(store.nextId()).isEqualTo(new JobId("s0-g1-1"));
                assertThat(store.nextId()).isEqualTo(new JobId("s0-g1-2"));
                assertThat(store.nextId()).isEqualTo(new JobId("s0-g1-3"));
            }
        }

        @Nested
        class Concurrency {

            // The race from the algorithm's atomic step, actually run.
            @Test
            void insertsWithSameKeyAtOnceCreateExactlyOneJob() throws Exception {
                List<Job> jobs = new ArrayList<>();
                for (int i = 0; i < THREADS; i++) {
                    jobs.add(job(store.nextId(), "acme", Optional.of("order-42")));
                }

                List<InsertResult> results = runTogether(jobs.stream()
                        .<Callable<InsertResult>>map(job -> () -> valueOf(store.insert(job)))
                        .toList());

                List<Job> stored = jobs.stream().filter(job -> stored(job.id()).isPresent()).toList();
                assertThat(stored).hasSize(1);
                assertThat(results).filteredOn(r -> r instanceof Inserted).hasSize(1);
                assertThat(results).filteredOn(r -> r instanceof Duplicate).hasSize(THREADS - 1)
                        .allSatisfy(r -> assertThat(((Duplicate) r).existing()).isEqualTo(stored.getFirst()));
            }

            @Test
            void idsStayUniqueAcrossThreads() throws Exception {
                int perThread = 100;
                List<Callable<List<JobId>>> tasks = new ArrayList<>();
                for (int t = 0; t < THREADS; t++) {
                    tasks.add(() -> {
                        List<JobId> ids = new ArrayList<>();
                        for (int i = 0; i < perThread; i++) {
                            ids.add(store.nextId());
                        }
                        return ids;
                    });
                }

                Set<JobId> unique = new HashSet<>();
                runTogether(tasks).forEach(unique::addAll);

                assertThat(unique).hasSize(THREADS * perThread);
            }
        }

        /**
         * Starts every task at the same instant, behind one latch, so they really overlap.
         * Started one by one, the first would usually finish before the last began and the
         * race would never happen.
         */
        private static <T> List<T> runTogether(List<Callable<T>> tasks) throws Exception {
            CountDownLatch start = new CountDownLatch(1);
            try (ExecutorService pool = Executors.newFixedThreadPool(tasks.size())) {
                List<Future<T>> futures = new ArrayList<>();
                for (Callable<T> task : tasks) {
                    futures.add(pool.submit(() -> {
                        start.await();
                        return task.call();
                    }));
                }
                start.countDown();
                List<T> results = new ArrayList<>();
                for (Future<T> future : futures) {
                    results.add(future.get());
                }
                return results;
            }
        }

        private Optional<Job> stored(JobId id) {
            return switch (store.get(id)) {
                case Ok(Optional<Job> job) -> job;
                case Err(StoreError error) -> throw new AssertionError("in-memory store failed: " + error);
            };
        }

        /** The in-memory store never fails, so every insert here must come back Ok. */
        private static InsertResult valueOf(Result<InsertResult, StoreError> result) {
            return switch (result) {
                case Ok(InsertResult value) -> value;
                case Err(StoreError error) -> throw new AssertionError("in-memory store failed: " + error);
            };
        }

        private static Job job(JobId id, String account, Optional<String> key) {
            return new Job(id, account, key, "payments", "charge_card", "{\"amount\":50}",
                    JobStatus.QUEUED, 0, 5, 0, Optional.empty(),
                    Optional.empty(), Optional.empty(), Optional.empty(), 1, NOW);
        }
    }
}
