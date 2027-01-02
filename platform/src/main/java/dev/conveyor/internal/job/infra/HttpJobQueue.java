package dev.conveyor.internal.job.infra;

import dev.conveyor.internal.api.rest.queue.QueueWire;
import dev.conveyor.internal.job.domain.Job;
import dev.conveyor.internal.job.domain.JobId;
import dev.conveyor.internal.job.usecases.StoreError;
import dev.conveyor.internal.job.usecases.StoreError.Unavailable;
import dev.conveyor.internal.job.usecases.getjob.GetJobStore;
import dev.conveyor.internal.job.usecases.submitjob.SubmitJobCommand;
import dev.conveyor.internal.job.usecases.submitjob.SubmitJobQueue;
import dev.conveyor.pkg.Result;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Optional;

/**
 * The api's way to the queue, over HTTP. To SubmitJob and GetJob it's just their store; they
 * don't know the jobs live in another pod.
 *
 * <p>Any failure to get an answer (refused, timed out, 5xx) becomes StoreError.Unavailable,
 * which the customer sees as 503 with Retry-After: the same as a local store that's down.
 */
public class HttpJobQueue implements SubmitJobQueue, GetJobStore {

    /** Short: if the queue doesn't answer a store or read in this time, tell the customer to retry. */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(5);

    private final RestClient http;

    public HttpJobQueue(String baseUrl) {
        HttpClient client = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(READ_TIMEOUT);
        this.http = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    @Override
    public Result<Answer, StoreError> enqueue(SubmitJobCommand command) {
        QueueWire.NewJob body = new QueueWire.NewJob(command.account(), command.idempotencyKey().orElse(null),
                command.function(), command.type(), command.payload().orElse(null));
        try {
            // exchange, not retrieve: 409 is a normal answer here, not an error to throw.
            return http.post().uri("/jobs").contentType(MediaType.APPLICATION_JSON).body(body)
                    .exchange((request, response) -> switch (response.getStatusCode().value()) {
                        case 201 -> created(response.bodyTo(QueueWire.JobIdReply.class));
                        case 200 -> existing(response.bodyTo(QueueWire.JobIdReply.class));
                        case 409 -> keyReused();
                        default -> unavailable("queue replied " + response.getStatusCode().value());
                    });
        } catch (RestClientException e) {
            return unavailable("queue unreachable: " + e.getMessage());
        }
    }

    @Override
    public Result<Optional<Job>, StoreError> get(JobId id) {
        try {
            return http.get().uri("/jobs/{id}", id.value())
                    .exchange((request, response) -> switch (response.getStatusCode().value()) {
                        case 200 -> found(response.bodyTo(QueueWire.JobView.class));
                        case 404 -> notFound();
                        default -> unavailable("queue replied " + response.getStatusCode().value());
                    });
        } catch (RestClientException e) {
            return unavailable("queue unreachable: " + e.getMessage());
        }
    }

    // Small helpers, so each switch arm above has one clear type for the compiler to infer.

    private static Result<Answer, StoreError> created(QueueWire.JobIdReply reply) {
        return Result.ok(new Answer.Created(new JobId(reply.jobId())));
    }

    private static Result<Answer, StoreError> existing(QueueWire.JobIdReply reply) {
        return Result.ok(new Answer.Existing(new JobId(reply.jobId())));
    }

    private static Result<Answer, StoreError> keyReused() {
        return Result.ok(new Answer.KeyReused());
    }

    private static Result<Optional<Job>, StoreError> found(QueueWire.JobView view) {
        return Result.ok(Optional.of(view.toJob()));
    }

    private static Result<Optional<Job>, StoreError> notFound() {
        return Result.ok(Optional.empty());
    }

    private static <T> Result<T, StoreError> unavailable(String reason) {
        return Result.err(new Unavailable(reason));
    }
}
