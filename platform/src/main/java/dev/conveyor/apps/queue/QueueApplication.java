package dev.conveyor.apps.queue;

import dev.conveyor.internal.api.rest.common.ApiErrorHandler;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Import;

import java.util.Map;

/**
 * One queue shard: stores jobs and hands them out with leases. In memory for now; on its
 * own disk later.
 *
 * <p>Scans only what this role needs: its own wiring and the queue's HTTP endpoints. The
 * customer-facing REST handlers belong to the api and aren't started here.
 *
 * <p>rest.common isn't scanned on purpose: its 256 KB body filter is the customer limit. A
 * job forwarded by the api carries the payload as escaped JSON text, so a payload just under
 * the limit can arrive here just over it, and would be refused after the api accepted it.
 * The shared error handler is imported on its own instead.
 */
@SpringBootApplication(scanBasePackages = {
        "dev.conveyor.apps.queue",
        "dev.conveyor.internal.api.rest.queue"
})
@Import(ApiErrorHandler.class)
public class QueueApplication {

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(QueueApplication.class);
        // The api listens on Spring's default 8080 and looks for the queue on 8081
        // (queue.url in ApiWiring), so both can run on one machine. Only a default:
        // SERVER_PORT or --server.port still wins.
        app.setDefaultProperties(Map.of("server.port", "8081"));
        app.run(args);
    }
}
