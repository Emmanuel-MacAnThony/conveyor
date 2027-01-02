package dev.conveyor.apps.queue;

import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * A real queue app on a free port, started once and shared by every test that needs one
 * (the api's end-to-end tests, the HTTP client's tests). Short waits so tests stay fast.
 */
public final class RunningQueue {

    private static ConfigurableApplicationContext context;

    private RunningQueue() {
    }

    /** The queue's base URL, starting it on first use. */
    public static synchronized String url() {
        if (context == null) {
            context = new SpringApplicationBuilder(QueueApplication.class)
                    .properties("server.port=0", "queue.claim-wait=300ms", "queue.sweep-interval=100ms")
                    .run();
            Runtime.getRuntime().addShutdownHook(new Thread(context::close));
        }
        return "http://localhost:" + context.getEnvironment().getProperty("local.server.port");
    }
}
