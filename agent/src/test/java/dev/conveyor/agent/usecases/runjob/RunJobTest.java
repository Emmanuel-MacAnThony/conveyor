package dev.conveyor.agent.usecases.runjob;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.conveyor.agent.infra.HttpCustomer;
import dev.conveyor.agent.pkg.Result;
import dev.conveyor.agent.usecases.runjob.Customer.CallError;
import dev.conveyor.agent.usecases.runjob.Customer.CallError.BodyTooLarge;
import dev.conveyor.agent.usecases.runjob.Customer.CallError.TimedOut;
import dev.conveyor.agent.usecases.runjob.Customer.CallError.Unreachable;
import dev.conveyor.agent.usecases.runjob.Customer.Reply;
import dev.conveyor.agent.usecases.runjob.Outcome.Permanent;
import dev.conveyor.agent.usecases.runjob.Outcome.Succeeded;
import dev.conveyor.agent.usecases.runjob.Outcome.TryAgain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Every test for "run a job through the customer's handler", in one place:
 * <ul>
 *   <li>{@link Logic}: what each answer means (success, permanent, try again). Customer is mocked.</li>
 *   <li>{@link Http}: HttpCustomer against a real HTTP server started inside the test.</li>
 *   <li>{@link Wait}: waiting for the handler to start listening.</li>
 * </ul>
 */
class RunJobTest {

    private static final CustomerJob JOB =
            new CustomerJob("s0-g1-7", "hash", "{\"text\":\"hello\"}", 1);

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    @ExtendWith(MockitoExtension.class)
    class Logic {

        @Mock
        private Customer customer;

        @InjectMocks
        private RunJob runJob;

        @Test
        void sendsTheJobUnchanged() {
            when(customer.send(JOB)).thenReturn(Result.ok(new Reply(200, "{}")));

            runJob.run(JOB);

            verify(customer).send(JOB);
        }

        @Test
        void answer200IsSuccessWithTheBodyAsResult() {
            when(customer.send(JOB)).thenReturn(Result.ok(new Reply(200, "{\"sha256\":\"2cf2\"}")));

            assertThat(runJob.run(JOB)).isEqualTo(new Succeeded("{\"sha256\":\"2cf2\"}"));
        }

        // 422 is the handler saying "don't retry, it will fail the same way".
        @Test
        void answer422IsPermanentWithTheBodyAsReason() {
            when(customer.send(JOB)).thenReturn(Result.ok(new Reply(422, "card declined")));

            assertThat(runJob.run(JOB)).isEqualTo(new Permanent("card declined"));
        }

        @Test
        void answer422WithNoBodyStillGetsAReason() {
            when(customer.send(JOB)).thenReturn(Result.ok(new Reply(422, "")));

            assertThat(runJob.run(JOB)).isEqualTo(new Permanent("no reason given"));
        }

        // Any other status might be temporary (a bad deploy, a dependency down), so retry.
        // Bounded by max attempts, so even a hopeless one ends in FAILED eventually.
        @ParameterizedTest
        @ValueSource(ints = {400, 404, 500, 503})
        void anyOtherAnswerIsTryAgain(int status) {
            when(customer.send(JOB)).thenReturn(Result.ok(new Reply(status, "oops")));

            assertThat(runJob.run(JOB)).isEqualTo(new TryAgain("customer answered " + status));
        }

        @Test
        void noAnswerInTimeIsTryAgain() {
            when(customer.send(JOB)).thenReturn(Result.err(new TimedOut()));

            assertThat(runJob.run(JOB)).isEqualTo(new TryAgain("no answer in time"));
        }

        // E.g. the handler container is restarting after a crash.
        @Test
        void unreachableIsTryAgain() {
            when(customer.send(JOB)).thenReturn(Result.err(new Unreachable("connection refused")));

            assertThat(runJob.run(JOB)).isEqualTo(new TryAgain("customer not reachable: connection refused"));
        }

        // Same code, same input, same oversized result: retrying can't help.
        @Test
        void oversizedResultIsPermanent() {
            when(customer.send(JOB)).thenReturn(Result.err(new BodyTooLarge()));

            assertThat(runJob.run(JOB)).isEqualTo(new Permanent("result over 256 KB"));
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    class Http {

        private static final JsonMapper JSON = JsonMapper.builder().build();

        private HttpServer server;

        @AfterEach
        void stopServer() {
            if (server != null) {
                server.stop(0);
            }
        }

        @Test
        void postsTheJobToRunAsJson() throws Exception {
            AtomicReference<String> method = new AtomicReference<>();
            AtomicReference<String> path = new AtomicReference<>();
            AtomicReference<String> contentType = new AtomicReference<>();
            AtomicReference<String> body = new AtomicReference<>();
            HttpCustomer customer = customerFor(exchange -> {
                method.set(exchange.getRequestMethod());
                path.set(exchange.getRequestURI().getPath());
                contentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
                body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                reply(exchange, 200, "{}");
            });

            customer.send(JOB);

            assertThat(method.get()).isEqualTo("POST");
            assertThat(path.get()).isEqualTo("/run");
            assertThat(contentType.get()).startsWith("application/json");
            JsonNode sent = JSON.readTree(body.get());
            assertThat(sent.get("job_id").asString()).isEqualTo("s0-g1-7");
            assertThat(sent.get("type").asString()).isEqualTo("hash");
            assertThat(sent.get("attempt").asInt()).isEqualTo(1);
            // The payload arrives as the object the app sent, not as a string holding JSON.
            assertThat(sent.get("payload").isObject()).isTrue();
            assertThat(sent.get("payload")).isEqualTo(JSON.readTree("{\"text\":\"hello\"}"));
        }

        // HttpCustomer reports what it got; deciding what a status means is RunJob's job.
        @ParameterizedTest
        @ValueSource(ints = {200, 422, 500})
        void returnsTheStatusAndBody(int status) throws Exception {
            HttpCustomer customer = customerFor(exchange -> reply(exchange, status, "body-" + status));

            assertThat(customer.send(JOB)).isEqualTo(Result.ok(new Reply(status, "body-" + status)));
        }

        @Test
        void aSlowHandlerTimesOut() throws Exception {
            HttpCustomer customer = customerFor(exchange -> {
                sleep(Duration.ofSeconds(2));
                reply(exchange, 200, "{}");
            }, Duration.ofMillis(200));

            assertThat(customer.send(JOB)).isEqualTo(Result.err(new TimedOut()));
        }

        @Test
        void nothingListeningIsUnreachable() throws Exception {
            HttpCustomer customer = new HttpCustomer(URI.create("http://127.0.0.1:" + closedPort()), Duration.ofSeconds(2));

            Result<Reply, CallError> result = customer.send(JOB);

            assertThat(result).isInstanceOf(Result.Err.class);
            assertThat(((Result.Err<Reply, CallError>) result).error()).isInstanceOf(Unreachable.class);
        }

        @Test
        void aResultAtTheCapIsAccepted() throws Exception {
            String body = "x".repeat(HttpCustomer.MAX_RESULT_BYTES);
            HttpCustomer customer = customerFor(exchange -> reply(exchange, 200, body));

            assertThat(customer.send(JOB)).isEqualTo(Result.ok(new Reply(200, body)));
        }

        @Test
        void aResultOverTheCapIsTooLarge() throws Exception {
            String body = "x".repeat(HttpCustomer.MAX_RESULT_BYTES + 1);
            HttpCustomer customer = customerFor(exchange -> reply(exchange, 200, body));

            assertThat(customer.send(JOB)).isEqualTo(Result.err(new BodyTooLarge()));
        }

        private HttpCustomer customerFor(Handler handler) throws IOException {
            return customerFor(handler, Duration.ofSeconds(2));
        }

        private HttpCustomer customerFor(Handler handler, Duration timeout) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                try {
                    handler.handle(exchange);
                } finally {
                    exchange.close();
                }
            });
            server.start();
            return new HttpCustomer(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), timeout);
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    class Wait {

        private HttpServer server;

        @AfterEach
        void stopServer() {
            if (server != null) {
                server.stop(0);
            }
        }

        // The usual start-up: both containers start together, the handler takes a moment.
        @Test
        void returnsTrueOnceTheHandlerStartsListening() throws Exception {
            int port = closedPort();
            Thread.ofVirtual().start(() -> {
                sleep(Duration.ofMillis(700));
                try {
                    server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
                    server.start();
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
            HttpCustomer customer = new HttpCustomer(URI.create("http://127.0.0.1:" + port), Duration.ofSeconds(2));

            assertThat(customer.waitUntilListening(Duration.ofSeconds(5))).isTrue();
        }

        // A handler that never comes up (wrong port, broken image) must not hang the agent forever.
        @Test
        void returnsFalseAfterTheLimit() throws Exception {
            HttpCustomer customer = new HttpCustomer(URI.create("http://127.0.0.1:" + closedPort()), Duration.ofSeconds(2));

            long start = System.nanoTime();
            boolean listening = customer.waitUntilListening(Duration.ofSeconds(1));
            Duration took = Duration.ofNanos(System.nanoTime() - start);

            assertThat(listening).isFalse();
            assertThat(took).isBetween(Duration.ofMillis(900), Duration.ofSeconds(3));
        }
    }

    // ── helpers ───────────────────────────────────────────────────────────────────

    @FunctionalInterface
    interface Handler {
        void handle(HttpExchange exchange) throws IOException;
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
    }

    /** A port nothing is listening on: open one, note it, close it. */
    private static int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
