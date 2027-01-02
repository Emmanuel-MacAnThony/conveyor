package dev.conveyor.apps.api;

import dev.conveyor.apps.queue.RunningQueue;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The api as the customer's front door to a queue in another process: what reaches the
 * queue, what comes back, and what the customer sees when the queue is down.
 */
class ApiForwardingTest {

    private static final String VALID_BODY = """
            {"function":"payments","type":"charge_card","payload":{"amount":50}}""";

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    @SpringBootTest(classes = ApiApplication.class)
    @AutoConfigureMockMvc
    class QueueUp {

        @DynamicPropertySource
        static void queue(DynamicPropertyRegistry registry) {
            registry.add("queue.url", RunningQueue::url);
        }

        @Autowired
        private MockMvcTester mvc;

        // The queue says 201 then 200; the customer sees 202 both times, with the same id.
        @Test
        void aRetryWithTheSameKeyGetsTheSameReply() {
            String key = "order-" + UUID.randomUUID();

            MvcTestResult first = submit(key, VALID_BODY);
            MvcTestResult retry = submit(key, VALID_BODY);

            assertThat(first).hasStatus(202);
            assertThat(retry).hasStatus(202);
            assertThat(retry.getResponse().getHeader("Location")).isEqualTo(first.getResponse().getHeader("Location"));
        }

        @Test
        void theSameKeyForDifferentWorkIs409() {
            String key = "order-" + UUID.randomUUID();
            submit(key, VALID_BODY);

            assertThat(submit(key, """
                    {"function":"payments","type":"charge_card","payload":{"amount":900}}"""))
                    .hasStatus(409)
                    .bodyJson().extractingPath("$.error").isEqualTo("key_reused");
        }

        private MvcTestResult submit(String key, String body) {
            return mvc.post().uri("/jobs").contentType(MediaType.APPLICATION_JSON)
                    .header("Idempotency-Key", key).content(body).exchange();
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────
    /** Nothing listens on port 1, so every call to the queue fails to connect. */
    @Nested
    @SpringBootTest(classes = ApiApplication.class, properties = "queue.url=http://localhost:1")
    @AutoConfigureMockMvc
    class QueueDown {

        @Autowired
        private MockMvcTester mvc;

        // A 400 with the queue down proves the api checked the request without calling it.
        @Test
        void anInvalidSubmitIs400WithoutCallingTheQueue() {
            assertThat(mvc.post().uri("/jobs").contentType(MediaType.APPLICATION_JSON)
                    .content("""
                            {"type":"charge_card"}""").exchange())
                    .hasStatus(400)
                    .bodyJson().extractingPath("$.error").isEqualTo("invalid_request");
        }

        // The customer retries later with the same key; that's safe, the key finds or creates.
        @Test
        void aValidSubmitIs503WithRetryAfter() {
            assertThat(mvc.post().uri("/jobs").contentType(MediaType.APPLICATION_JSON).content(VALID_BODY).exchange())
                    .hasStatus(503)
                    .hasHeader("Retry-After", "1")
                    .bodyJson().extractingPath("$.error").isEqualTo("store_unavailable");
        }

        @Test
        void aReadIs503() {
            assertThat(mvc.get().uri("/jobs/s0-g1-1").exchange())
                    .hasStatus(503)
                    .bodyJson().extractingPath("$.error").isEqualTo("store_unavailable");
        }
    }
}
