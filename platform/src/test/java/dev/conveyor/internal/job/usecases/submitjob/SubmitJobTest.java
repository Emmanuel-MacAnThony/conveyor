package dev.conveyor.internal.job.usecases.submitjob;

import dev.conveyor.internal.job.domain.JobId;
import dev.conveyor.internal.api.rest.jobs.SubmitJobController;
import dev.conveyor.internal.job.usecases.StoreError.Unavailable;
import dev.conveyor.internal.job.usecases.submitjob.Accepted.Created;
import dev.conveyor.internal.job.usecases.submitjob.Accepted.Existing;
import dev.conveyor.internal.job.usecases.submitjob.SubmitError.InvalidRequest;
import dev.conveyor.internal.job.usecases.submitjob.SubmitError.KeyReused;
import dev.conveyor.internal.job.usecases.submitjob.SubmitError.StoreUnavailable;
import dev.conveyor.internal.job.usecases.submitjob.SubmitJobQueue.Answer;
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

import java.util.Optional;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Every test for "submit a job", in one place:
 * <ul>
 *   <li>{@link Logic}: what the api's SubmitJob decides: check the request, hand it to the
 *       queue, pass the answer on. The queue is mocked.</li>
 *   <li>{@link Http}: {@code POST /jobs}, HTTP in and out. SubmitJob is mocked.</li>
 * </ul>
 * What the queue does with the job (ids, taken keys) is in EnqueueJobTest.
 */
class SubmitJobTest {

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    @ExtendWith(MockitoExtension.class)
    class Logic {

        @Mock
        private SubmitJobQueue queue;

        private SubmitJob submitJob;

        @BeforeEach
        void setUp() {
            submitJob = new SubmitJob(queue);
        }

        @Nested
        class Forwarding {

            private static final SubmitJobCommand VALID =
                    command(Optional.of("order-42"), "payments", "charge_card", "{\"amount\":50}");

            // The queue gets exactly what the customer sent; it assigns the id and stores it.
            @Test
            void aValidRequestIsHandedToTheQueueAsSent() {
                when(queue.enqueue(VALID)).thenReturn(Result.ok(new Answer.Created(new JobId("s0-g1-7"))));

                submitJob.submit(VALID);

                verify(queue).enqueue(VALID);
            }

            @Test
            void storedAsNewIsCreated() {
                when(queue.enqueue(VALID)).thenReturn(Result.ok(new Answer.Created(new JobId("s0-g1-7"))));

                assertThat(submitJob.submit(VALID)).isEqualTo(Result.ok(new Created(new JobId("s0-g1-7"))));
            }

            @Test
            void anExistingJobForTheKeyIsExisting() {
                when(queue.enqueue(VALID)).thenReturn(Result.ok(new Answer.Existing(new JobId("s0-g1-1"))));

                assertThat(submitJob.submit(VALID)).isEqualTo(Result.ok(new Existing(new JobId("s0-g1-1"))));
            }

            @Test
            void aKeyReusedForDifferentWorkIsKeyReused() {
                when(queue.enqueue(VALID)).thenReturn(Result.ok(new Answer.KeyReused()));

                assertThat(submitJob.submit(VALID)).isEqualTo(Result.err(new KeyReused()));
            }

            // Down or unreachable, it's the same to the customer: 503, retry with the same key.
            @Test
            void aQueueThatCantStoreIsStoreUnavailable() {
                when(queue.enqueue(VALID)).thenReturn(Result.err(new Unavailable("queue unreachable")));

                assertThat(submitJob.submit(VALID)).isEqualTo(Result.err(new StoreUnavailable("queue unreachable")));
            }
        }

        @Nested
        class Validation {

            @ParameterizedTest(name = "{0}")
            @MethodSource("invalidRequests")
            void invalidRequestIsRejectedWithoutCallingTheQueue(String why, SubmitJobCommand command) {
                Result<Accepted, SubmitError> result = submitJob.submit(command);

                assertThat(errorOf(result)).isInstanceOf(InvalidRequest.class);
                verify(queue, never()).enqueue(any());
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
                when(queue.enqueue(any())).thenReturn(Result.ok(new Answer.Created(new JobId("s0-g1-7"))));

                Result<Accepted, SubmitError> result = submitJob.submit(command(Optional.of("k".repeat(255)), "payments", "charge_card", "{}"));

                assertThat(result).isEqualTo(Result.ok(new Created(new JobId("s0-g1-7"))));
            }
        }

        private static SubmitError errorOf(Result<Accepted, SubmitError> result) {
            return switch (result) {
                case Err(SubmitError error) -> error;
                case Ok(Accepted accepted) -> throw new AssertionError("expected an error, got " + accepted);
            };
        }

        private static SubmitJobCommand command(Optional<String> key, String function, String type, String payload) {
            return new SubmitJobCommand("demo", key, function, type, Optional.of(payload));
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
        @SpringBootApplication(scanBasePackages = {"dev.conveyor.internal.api.rest.common", "dev.conveyor.internal.api.rest.jobs"})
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
