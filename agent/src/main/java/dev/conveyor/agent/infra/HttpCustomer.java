package dev.conveyor.agent.infra;

import dev.conveyor.agent.pkg.Result;
import dev.conveyor.agent.usecases.runjob.Customer;
import dev.conveyor.agent.usecases.runjob.CustomerJob;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;

/** The real Customer: {@code POST /run} to the handler in the same pod, over localhost. */
public class HttpCustomer implements Customer {

    public static final int MAX_RESULT_BYTES = Customer.MAX_RESULT_BYTES;

    private static final Duration POLL_EVERY = Duration.ofMillis(500);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final URI baseUrl;
    private final Duration timeout;
    // Plain HTTP/1.1: the handler is a stranger's server on localhost. The JDK's default
    // (HTTP/2) would first try an upgrade, which some small servers handle badly.
    private final HttpClient http;

    public HttpCustomer(URI baseUrl, Duration timeout) {
        this.baseUrl = baseUrl;
        this.timeout = timeout;
        this.http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(timeout)
                .build();
    }

    @Override
    public Result<Reply, CallError> send(CustomerJob job) {
        HttpRequest request = HttpRequest.newBuilder(baseUrl.resolve("/run"))
                .header("Content-Type", "application/json")
                // Covers the wait for the handler to start answering, which is where a
                // slow or stuck handler shows up.
                .timeout(timeout)
                .POST(HttpRequest.BodyPublishers.ofString(jsonOf(job)))
                .build();
        try {
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = response.body()) {
                // Read at most one byte past the cap: enough to know it's too big, without
                // letting a runaway handler fill the agent's memory.
                byte[] bytes = body.readNBytes(MAX_RESULT_BYTES + 1);
                if (bytes.length > MAX_RESULT_BYTES) {
                    return Result.err(new CallError.BodyTooLarge());
                }
                return Result.ok(new Reply(response.statusCode(), new String(bytes, StandardCharsets.UTF_8)));
            }
        } catch (HttpConnectTimeoutException e) {
            // Checked first: it's a kind of HttpTimeoutException, but it means "couldn't
            // connect", not "connected and the handler was slow".
            return Result.err(new CallError.Unreachable("connect timed out"));
        } catch (HttpTimeoutException e) {
            return Result.err(new CallError.TimedOut());
        } catch (IOException e) {
            return Result.err(new CallError.Unreachable(describe(e)));
        } catch (InterruptedException e) {
            // We're being stopped mid-call (pod shutting down). Keep the flag so the loop
            // sees it; the job will be retried.
            Thread.currentThread().interrupt();
            return Result.err(new CallError.Unreachable("agent stopping"));
        }
    }

    /** True once something accepts connections on the handler's port, false if not within {@code maxWait}. */
    public boolean waitUntilListening(Duration maxWait) {
        InetSocketAddress address = new InetSocketAddress(baseUrl.getHost(), portOf(baseUrl));
        Instant deadline = Instant.now().plus(maxWait);
        while (true) {
            // Only a TCP connect: asks nothing of the handler beyond what the contract
            // already requires, and sends no job.
            try (Socket socket = new Socket()) {
                socket.connect(address, (int) POLL_EVERY.toMillis());
                return true;
            } catch (IOException notYet) {
                Duration left = Duration.between(Instant.now(), deadline);
                if (left.isNegative() || left.isZero()) {
                    return false;
                }
                try {
                    Thread.sleep(left.compareTo(POLL_EVERY) < 0 ? left : POLL_EVERY);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
    }

    /**
     * The job as JSON. The payload goes in as JSON, not as a string holding JSON, so the
     * handler gets back exactly the object its app submitted.
     */
    private static String jsonOf(CustomerJob job) {
        ObjectNode node = JSON.createObjectNode();
        node.put("job_id", job.jobId());
        node.put("type", job.type());
        JsonNode payload = job.payload() == null || job.payload().isBlank()
                ? JSON.nullNode()
                : JSON.readTree(job.payload());
        node.set("payload", payload);
        node.put("attempt", job.attempt());
        return JSON.writeValueAsString(node);
    }

    // A refused connection often has no message; the class name still says what happened.
    private static String describe(IOException e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }

    private static int portOf(URI uri) {
        return uri.getPort() != -1 ? uri.getPort() : 80;
    }
}
