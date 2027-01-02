package dev.conveyor.internal.api.rest.queue;

import dev.conveyor.apps.queue.QueueApplication;
import dev.conveyor.internal.job.usecases.MovableClock;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The queue's HTTP endpoints, with the real queue app (real use cases, real store) and a
 * clock the tests move. Each test uses its own function name, so tests sharing the app
 * never claim each other's jobs.
 */
@SpringBootTest(classes = QueueApplication.class,
        properties = {"queue.claim-wait=200ms", "queue.sweep-interval=50ms"})
@AutoConfigureMockMvc
@Import(QueueApiTest.TestClock.class)
class QueueApiTest {

    private static final Instant START = Instant.parse("2027-01-02T10:00:00Z");

    @TestConfiguration
    static class TestClock {
        // @Primary wins over the real clock in QueueWiring, so every use case uses this one.
        @Bean
        @Primary
        MovableClock movableClock() {
            return new MovableClock(START);
        }
    }

    @Autowired
    private MockMvcTester mvc;

    @Autowired
    private MovableClock clock;

    private final ObjectMapper json = new ObjectMapper();

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    class Jobs {

        @Test
        void aNewJobIs201WithItsId() {
            assertThat(enqueue(newJob(fn(), "order-" + UUID.randomUUID(), "{\"a\":1}")))
                    .hasStatus(201)
                    .bodyJson().extractingPath("$.job_id").asString().matches("s0-g1-\\d+");
        }

        // 200, not 201: nothing new was stored. The api turns both into 202 for the customer.
        @Test
        void theSameKeyAndRequestAgainIs200WithTheSameId() {
            String body = newJob(fn(), "order-" + UUID.randomUUID(), "{\"a\":1}");
            String first = jobIdOf(enqueue(body));

            assertThat(enqueue(body))
                    .hasStatus(200)
                    .bodyJson().extractingPath("$.job_id").isEqualTo(first);
        }

        @Test
        void theSameKeyForDifferentWorkIs409() {
            String function = fn();
            String key = "order-" + UUID.randomUUID();
            enqueue(newJob(function, key, "{\"a\":1}"));

            assertThat(enqueue(newJob(function, key, "{\"a\":2}")))
                    .hasStatus(409)
                    .bodyJson().extractingPath("$.error").isEqualTo("key_reused");
        }

        // Every field, so the api can check the owner and show what it wants.
        @Test
        void aStoredJobCanBeReadBackWithEveryField() {
            String function = fn();
            String id = jobIdOf(enqueue(newJob(function, "order-42-" + function, "{\"a\":1}")));

            assertThat(mvc.get().uri("/jobs/" + id).exchange())
                    .hasStatus(200)
                    .bodyJson().isLenientlyEqualTo("""
                            {"job_id": "%s", "account": "demo", "idempotency_key": "order-42-%s",
                             "function": "%s", "type": "t", "payload": "{\\"a\\":1}",
                             "status": "QUEUED", "attempts": 0, "max_attempts": 5, "lease_number": 0,
                             "run": 1, "created_at": "%s"}"""
                            .formatted(id, function, function, clock.instant()));
        }

        @Test
        void anUnknownJobIs404() {
            assertThat(mvc.get().uri("/jobs/s0-g1-999999").exchange())
                    .hasStatus(404)
                    .bodyJson().extractingPath("$.error").isEqualTo("not_found");
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    class Claim {

        @Test
        void aWaitingJobIsHandedOutWithItsLease() {
            String function = fn();
            String id = jobIdOf(enqueue(newJob(function, null, "{\"a\":1}")));

            assertThat(claim(function))
                    .hasStatus(200)
                    .bodyJson().isLenientlyEqualTo("""
                            {"job_id": "%s", "type": "t", "payload": "{\\"a\\":1}", "attempt": 1,
                             "lease_number": 1, "lease_expires_at": "%s"}"""
                            .formatted(id, clock.instant().plusSeconds(30)));
        }

        // Waited the full claim-wait (200 ms here) and nothing came: 204, ask again.
        @Test
        void nothingWithinTheWaitIs204() {
            assertThat(claim(fn())).hasStatus(204);
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    class Heartbeats {

        @Test
        void aValidHeartbeatIs200WithTheNewExpiry() {
            String id = claimedJob();

            assertThat(heartbeat(id, 1))
                    .hasStatus(200)
                    .bodyJson().isLenientlyEqualTo("""
                            {"lease_expires_at": "%s"}""".formatted(clock.instant().plusSeconds(30)));
        }

        // 409 tells the agent "stop: you don't own this job any more". Not worth retrying.
        @Test
        void aHeartbeatOnAnOldLeaseIs409LeaseLost() {
            String id = claimedJob();

            assertThat(heartbeat(id, 7))
                    .hasStatus(409)
                    .bodyJson().isLenientlyEqualTo("""
                            {"error": "lease_lost", "message": "lease 7 is not the current lease (1)"}""");
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    class Reports {

        @Test
        void succeededIs200AndTheJobSucceeded() {
            assertThat(report(claimedJob(), """
                    {"account": "demo", "lease_number": 1, "outcome": "succeeded", "result": "{\\"h\\":1}"}"""))
                    .hasStatus(200)
                    .bodyJson().isLenientlyEqualTo("""
                            {"status": "SUCCEEDED"}""");
        }

        @Test
        void permanentIs200AndTheJobFailed() {
            assertThat(report(claimedJob(), """
                    {"account": "demo", "lease_number": 1, "outcome": "permanent", "reason": "bad input"}"""))
                    .hasStatus(200)
                    .bodyJson().isLenientlyEqualTo("""
                            {"status": "FAILED"}""");
        }

        @Test
        void tryAgainIs200AndTheJobWaitsToRetry() {
            assertThat(report(claimedJob(), """
                    {"account": "demo", "lease_number": 1, "outcome": "try_again", "reason": "handler returned 503"}"""))
                    .hasStatus(200)
                    .bodyJson().isLenientlyEqualTo("""
                            {"status": "RETRY_WAIT"}""");
        }

        @Test
        void releaseIs200AndTheJobIsQueuedAgain() {
            assertThat(report(claimedJob(), """
                    {"account": "demo", "lease_number": 1, "outcome": "release"}"""))
                    .hasStatus(200)
                    .bodyJson().isLenientlyEqualTo("""
                            {"status": "QUEUED"}""");
        }

        @Test
        void aReportOnAnOldLeaseIs409LeaseLost() {
            assertThat(report(claimedJob(), """
                    {"account": "demo", "lease_number": 7, "outcome": "succeeded", "result": "{}"}"""))
                    .hasStatus(409)
                    .bodyJson().extractingPath("$.error").isEqualTo("lease_lost");
        }

        @Test
        void anUnknownOutcomeIs400() {
            assertThat(report(claimedJob(), """
                    {"account": "demo", "lease_number": 1, "outcome": "done"}"""))
                    .hasStatus(400)
                    .bodyJson().extractingPath("$.error").isEqualTo("invalid_report");
        }

        // A failure with no reason leaves the customer guessing why their job is retrying.
        @Test
        void tryAgainWithoutAReasonIs400() {
            assertThat(report(claimedJob(), """
                    {"account": "demo", "lease_number": 1, "outcome": "try_again"}"""))
                    .hasStatus(400)
                    .bodyJson().extractingPath("$.error").isEqualTo("invalid_report");
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    class Sweep {

        // No request asks for it: the sweep runs on its own (every 50 ms here) and takes back
        // a lease that ran out.
        @Test
        void anExpiredLeaseIsTakenBackWithoutAnyRequest() throws Exception {
            String id = claimedJob();

            clock.set(clock.instant().plusSeconds(31));

            String status = "LEASED";
            for (int i = 0; i < 40 && status.equals("LEASED"); i++) {
                Thread.sleep(50);
                status = json.readTree(mvc.get().uri("/jobs/" + id).exchange().getResponse().getContentAsString())
                        .get("status").asString();
            }
            assertThat(status).isEqualTo("QUEUED");
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    class Errors {

        // The queue uses the same shared error handler as the api, so callers parse every
        // failure the same way.
        @Test
        void aBodyThatIsNotJsonIs400MalformedJson() {
            assertThat(enqueue("{not json"))
                    .hasStatus(400)
                    .bodyJson().extractingPath("$.error").isEqualTo("malformed_json");
        }

        // Spring's own request errors keep their status; a wrong content type is the caller's
        // mistake (415), not a queue bug (500).
        @Test
        void aWrongContentTypeKeeps415() {
            assertThat(mvc.post().uri("/jobs").contentType(MediaType.TEXT_PLAIN).content("hello").exchange())
                    .hasStatus(415)
                    .bodyJson().extractingPath("$.error").isEqualTo("unsupported_media_type");
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────

    /** A function name no other test uses, so each test has its own line. */
    private static String fn() {
        return "fn-" + UUID.randomUUID();
    }

    private static String newJob(String function, String key, String payload) {
        return """
                {"account": "demo", "idempotency_key": %s, "function": "%s", "type": "t", "payload": %s}"""
                .formatted(key == null ? "null" : "\"" + key + "\"", function, quoted(payload));
    }

    /** The payload travels as JSON text inside a string. */
    private static String quoted(String text) {
        return "\"" + text.replace("\"", "\\\"") + "\"";
    }

    private MvcTestResult enqueue(String body) {
        return mvc.post().uri("/jobs").contentType(MediaType.APPLICATION_JSON).content(body).exchange();
    }

    private MvcTestResult claim(String function) {
        return mvc.post().uri("/claim").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"account": "demo", "function": "%s"}""".formatted(function))
                .exchange();
    }

    private MvcTestResult heartbeat(String id, long leaseNumber) {
        return mvc.post().uri("/jobs/" + id + "/heartbeat").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"account": "demo", "lease_number": %d}""".formatted(leaseNumber))
                .exchange();
    }

    private MvcTestResult report(String id, String body) {
        return mvc.post().uri("/jobs/" + id + "/report").contentType(MediaType.APPLICATION_JSON)
                .content(body).exchange();
    }

    /** Stores a job in a fresh line and claims it: lease 1, held until now + 30 s. */
    private String claimedJob() {
        String function = fn();
        enqueue(newJob(function, null, "{}"));
        return jobIdOf(claim(function));
    }

    private String jobIdOf(MvcTestResult result) {
        try {
            JsonNode body = json.readTree(result.getResponse().getContentAsString());
            return body.get("job_id").asString();
        } catch (Exception e) {
            throw new AssertionError("no job_id in reply: " + e.getMessage(), e);
        }
    }
}
