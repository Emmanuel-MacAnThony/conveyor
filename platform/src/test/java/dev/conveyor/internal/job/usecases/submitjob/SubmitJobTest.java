package dev.conveyor.internal.job.usecases.submitjob;

import dev.conveyor.internal.job.domain.Job;
import dev.conveyor.internal.job.domain.JobId;
import dev.conveyor.internal.api.rest.SubmitJobController;
import dev.conveyor.internal.job.domain.JobStatus;
import dev.conveyor.internal.job.infra.InMemoryJobStore;
import dev.conveyor.internal.job.usecases.StoreError;
import dev.conveyor.internal.job.usecases.StoreError.Unavailable;
import dev.conveyor.internal.job.usecases.submitjob.Accepted.Created;
import dev.conveyor.internal.job.usecases.submitjob.Accepted.Existing;
import dev.conveyor.internal.job.usecases.submitjob.SubmitError.InvalidRequest;
import dev.conveyor.internal.job.usecases.submitjob.SubmitError.KeyReused;
import dev.conveyor.internal.job.usecases.submitjob.SubmitError.StoreUnavailable;
import dev.conveyor.internal.job.usecases.submitjob.SubmitJobStore.InsertResult;
import dev.conveyor.internal.job.usecases.submitjob.SubmitJobStore.InsertResult.Duplicate;
import dev.conveyor.internal.job.usecases.submitjob.SubmitJobStore.InsertResult.Inserted;
import dev.conveyor.pkg.Result;
import dev.conveyor.pkg.Result.Err;
import dev.conveyor.pkg.Result.Ok;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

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
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Every test for "submit a job", in one place:
 * <ul>
 *   <li>{@link Logic}: what SubmitJob decides. The store is mocked.</li>
 *   <li>{@link Store}: the guarantees Logic takes on trust (atomic key check, unique ids),
 *       proven against the real in-memory store. The disk store must pass these too.</li>
 *   <li>{@link Http}: {@code POST /jobs}, HTTP in and out. SubmitJob is mocked.</li>
 * </ul>
 */
class SubmitJobTest {

    private static final Instant NOW = Instant.parse("2026-12-30T10:00:00Z");

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    @ExtendWith(MockitoExtension.class)
    class Logic {

        private static final JobId NEW_ID = new JobId("s0-g1-7");
        private static final JobId ORIGINAL_ID = new JobId("s0-g1-1");

        @Mock
        private SubmitJobStore store;

        private SubmitJob submitJob;

        @BeforeEach
        void setUp() {
            submitJob = new SubmitJob(store, Clock.fixed(NOW, ZoneOffset.UTC));
            // lenient: invalid requests must stop before asking the store for anything,
            // so the Validation tests deliberately never use this stub.
            lenient().when(store.nextId()).thenReturn(NEW_ID);
        }

        @Nested
        class NewJob {

            @Test
            void isSavedQueuedWithFreshCounters() {
                when(store.insert(any())).thenReturn(inserted());

                Result<Accepted, SubmitError> result = submitJob.submit(command(Optional.of("order-42"), "payments", "charge_card", "{\"amount\":50}"));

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

                Result<Accepted, SubmitError> result = submitJob.submit(command(Optional.empty(), "payments", "charge_card", "{}"));

                assertThat(result).isEqualTo(Result.ok(new Created(NEW_ID)));
                assertThat(savedJob().idempotencyKey()).isEmpty();
            }

            @Test
            void withoutPayloadIsSavedWithEmptyObject() {
                when(store.insert(any())).thenReturn(inserted());

                submitJob.submit(new SubmitJobCommand("demo", Optional.empty(), "payments", "charge_card", Optional.empty()));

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
                Result<Accepted, SubmitError> result = submitJob.submit(command(Optional.of("order-42"), "payments", "charge_card", "{\"amount\":50}"));

                assertThat(result).isEqualTo(Result.ok(new Existing(ORIGINAL_ID)));
            }

            @Test
            void withDifferentPayloadIsRejected() {
                Result<Accepted, SubmitError> result = submitJob.submit(command(Optional.of("order-42"), "payments", "charge_card", "{\"amount\":900}"));

                assertThat(result).isEqualTo(Result.err(new KeyReused()));
            }

            @Test
            void withDifferentTypeIsRejected() {
                Result<Accepted, SubmitError> result = submitJob.submit(command(Optional.of("order-42"), "payments", "refund", "{\"amount\":50}"));

                assertThat(result).isEqualTo(Result.err(new KeyReused()));
            }

            @Test
            void withDifferentFunctionIsRejected() {
                Result<Accepted, SubmitError> result = submitJob.submit(command(Optional.of("order-42"), "billing", "charge_card", "{\"amount\":50}"));

                assertThat(result).isEqualTo(Result.err(new KeyReused()));
            }
        }

        // The store can fail (disk error, shard down). That is an expected outcome, so it
        // comes back as a value the caller must handle, not as an exception.
        @Nested
        class StoreFailure {

            @Test
            void storeUnavailableIsReportedWithItsReason() {
                when(store.insert(any())).thenReturn(Result.err(new Unavailable("disk full")));

                Result<Accepted, SubmitError> result = submitJob.submit(command(Optional.of("order-42"), "payments", "charge_card", "{}"));

                assertThat(result).isEqualTo(Result.err(new StoreUnavailable("disk full")));
            }
        }

        @Nested
        class Validation {

            @ParameterizedTest(name = "{0}")
            @MethodSource("invalidRequests")
            void invalidRequestIsRejectedBeforeTouchingTheStore(String why, SubmitJobCommand command) {
                Result<Accepted, SubmitError> result = submitJob.submit(command);

                assertThat(errorOf(result)).isInstanceOf(InvalidRequest.class);
                verify(store, never()).insert(any());
            }

            static Stream<Arguments> invalidRequests() {
                return Stream.of(
                        Arguments.of("missing function", command(Optional.empty(), null, "charge_card", "{}")),
                        Arguments.of("blank function", command(Optional.empty(), "  ", "charge_card", "{}")),
                        Arguments.of("missing type", command(Optional.empty(), "payments", null, "{}")),
                        Arguments.of("blank type", command(Optional.empty(), "payments", "", "{}")),
                        Arguments.of("empty key", command(Optional.of(""), "payments", "charge_card", "{}")),
                        Arguments.of("256-char key", command(Optional.of("k".repeat(256)), "payments", "charge_card", "{}")),
                        Arguments.of("non-ASCII key", command(Optional.of("ключ-42"), "payments", "charge_card", "{}")),
                        Arguments.of("control char in key", command(Optional.of("order\t42"), "payments", "charge_card", "{}")));
            }

            // The boundary itself must pass, or "1–255" isn't what we built.
            @Test
            void keyOfExactly255CharactersIsAccepted() {
                when(store.insert(any())).thenReturn(inserted());

                Result<Accepted, SubmitError> result = submitJob.submit(command(Optional.of("k".repeat(255)), "payments", "charge_card", "{}"));

                assertThat(result).isEqualTo(Result.ok(new Created(NEW_ID)));
            }
        }

        private static Result<InsertResult, StoreError> inserted() {
            return Result.ok(new Inserted());
        }

        private static SubmitError errorOf(Result<Accepted, SubmitError> result) {
            return switch (result) {
                case Err(SubmitError error) -> error;
                case Ok(Accepted accepted) -> throw new AssertionError("expected an error, got " + accepted);
            };
        }

        private Job savedJob() {
            ArgumentCaptor<Job> captor = ArgumentCaptor.forClass(Job.class);
            verify(store).insert(captor.capture());
            return captor.getValue();
        }

        private static SubmitJobCommand command(Optional<String> key, String function, String type, String payload) {
            return new SubmitJobCommand("demo", key, function, type, Optional.of(payload));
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

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    @WebMvcTest(SubmitJobController.class)
    class Http {

        /**
         * Tells the web test where to start. It scans only the REST handlers. Without it,
         * the web test would search upwards for an app class and not find one, because
         * the real mains live in apps.*, which isn't above this package.
         */
        @SpringBootApplication(scanBasePackages = "dev.conveyor.internal.api.rest")
        static class WebLayer {
        }

        private static final String VALID_BODY = """
                {"function":"payments","type":"charge_card","payload":{"amount":50}}""";

        @Autowired
        private MockMvcTester mvc;

        @MockitoBean
        private SubmitJob submitJob;

        @Nested
        class Success {

            @Test
            void newJobReplies202WithIdAndLocation() {
                when(submitJob.submit(any())).thenReturn(Result.ok(new Created(new JobId("s0-g1-7"))));

                assertThat(post(VALID_BODY))
                        .hasStatus(202)
                        .hasHeader("Location", "/jobs/s0-g1-7")
                        .bodyJson().isLenientlyEqualTo("""
                                {"job_id":"s0-g1-7"}""");
            }

            // A retry must look exactly like the first reply, so the customer needs no special case.
            @Test
            void retryReplies202WithTheOriginalId() {
                when(submitJob.submit(any())).thenReturn(Result.ok(new Existing(new JobId("s0-g1-1"))));

                assertThat(post(VALID_BODY))
                        .hasStatus(202)
                        .hasHeader("Location", "/jobs/s0-g1-1")
                        .bodyJson().isLenientlyEqualTo("""
                                {"job_id":"s0-g1-1"}""");
            }
        }

        @Nested
        class Errors {

            @Test
            void reusedKeyReplies409() {
                when(submitJob.submit(any())).thenReturn(Result.err(new KeyReused()));

                assertThat(post(VALID_BODY))
                        .hasStatus(409)
                        .bodyJson().extractingPath("$.error").isEqualTo("key_reused");
            }

            @Test
            void invalidRequestReplies400WithTheReason() {
                when(submitJob.submit(any())).thenReturn(Result.err(new InvalidRequest("function is required")));

                assertThat(post(VALID_BODY))
                        .hasStatus(400)
                        .bodyJson().isLenientlyEqualTo("""
                                {"error":"invalid_request","message":"function is required"}""");
            }

            // The customer should retry later with the same key: that is safe, because the
            // key either finds the original job or creates it, never twice.
            @Test
            void storeUnavailableReplies503WithRetryAfter() {
                when(submitJob.submit(any())).thenReturn(Result.err(new StoreUnavailable("disk full")));

                assertThat(post(VALID_BODY))
                        .hasStatus(503)
                        .hasHeader("Retry-After", "1")
                        .bodyJson().extractingPath("$.error").isEqualTo("store_unavailable");
            }

            // A bug is not a planned outcome: it becomes a 500 with our error shape, and its
            // details (which may name internals) stay in our logs, not in the customer's reply.
            @Test
            void unexpectedFailureReplies500WithoutLeakingDetails() {
                when(submitJob.submit(any())).thenThrow(new IllegalStateException("secret internal detail"));

                assertThat(post(VALID_BODY))
                        .hasStatus(500)
                        .bodyJson().extractingPath("$.error").isEqualTo("internal_error");
                assertThat(post(VALID_BODY)).bodyText().doesNotContain("secret");
            }

            @Test
            void bodyThatIsNotJsonReplies400() {
                assertThat(post("{not json"))
                        .hasStatus(400)
                        .bodyJson().extractingPath("$.error").isEqualTo("malformed_json");
                verify(submitJob, never()).submit(any());
            }

            @Test
            void bodyOver256KbReplies413() {
                String huge = """
                        {"function":"payments","type":"charge_card","payload":{"blob":"%s"}}"""
                        .formatted("x".repeat(300 * 1024));

                assertThat(post(huge)).hasStatus(413);
                verify(submitJob, never()).submit(any());
            }

            @Test
            void nonJsonContentTypeReplies415() {
                assertThat(mvc.post().uri("/jobs").contentType(MediaType.TEXT_PLAIN).content(VALID_BODY))
                        .hasStatus(415)
                        .bodyJson().extractingPath("$.error").isEqualTo("unsupported_media_type");
                verify(submitJob, never()).submit(any());
            }
        }

        @Nested
        class PassThrough {

            @Test
            void requestReachesTheUseCaseAsSent() {
                when(submitJob.submit(any())).thenReturn(Result.ok(new Created(new JobId("s0-g1-7"))));

                assertThat(mvc.post().uri("/jobs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Idempotency-Key", "order-42")
                        .content(VALID_BODY))
                        .hasStatus(202);

                // Until API keys exist, every request belongs to the demo account.
                assertThat(sentCommand()).isEqualTo(new SubmitJobCommand(
                        "demo", Optional.of("order-42"), "payments", "charge_card", Optional.of("{\"amount\":50}")));
            }

            // Same meaning, different bytes: a retry that re-serialises its JSON in another
            // key order or spacing must still match the original, not get 409 key_reused.
            // Keys are sorted at every depth; array order is kept, because in JSON it has meaning.
            @Test
            void payloadIsSentWithKeysSortedAtEveryDepth() {
                when(submitJob.submit(any())).thenReturn(Result.ok(new Created(new JobId("s0-g1-7"))));

                assertThat(post("""
                        {"function":"payments","type":"charge_card",
                         "payload":{ "b": 2, "a": {"d": 1, "c": [{"z": 1, "y": 2}, 3]} }}"""))
                        .hasStatus(202);

                assertThat(sentCommand().payload()).contains("""
                        {"a":{"c":[{"y":2,"z":1},3],"d":1},"b":2}""");
            }

            @Test
            void noKeyHeaderAndNoPayloadArriveAsEmpty() {
                when(submitJob.submit(any())).thenReturn(Result.ok(new Created(new JobId("s0-g1-7"))));

                assertThat(post("""
                        {"function":"payments","type":"charge_card"}"""))
                        .hasStatus(202);

                assertThat(sentCommand()).isEqualTo(new SubmitJobCommand(
                        "demo", Optional.empty(), "payments", "charge_card", Optional.empty()));
            }
        }

        private MockMvcTester.MockMvcRequestBuilder post(String body) {
            return mvc.post().uri("/jobs").contentType(MediaType.APPLICATION_JSON).content(body);
        }

        private SubmitJobCommand sentCommand() {
            ArgumentCaptor<SubmitJobCommand> captor = ArgumentCaptor.forClass(SubmitJobCommand.class);
            verify(submitJob).submit(captor.capture());
            return captor.getValue();
        }
    }
}
