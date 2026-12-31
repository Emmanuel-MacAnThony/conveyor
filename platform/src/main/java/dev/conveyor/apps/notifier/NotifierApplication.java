package dev.conveyor.apps.notifier;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Sends each finished job's result to the customer's webhook, with retries and an event id.
 *
 * <p>Scans only its own package for now. Each milestone adds the internal packages
 * this role needs, so a pod starts its own piece and nothing else.
 */
@SpringBootApplication
public class NotifierApplication {

    public static void main(String[] args) {
        SpringApplication.run(NotifierApplication.class, args);
    }
}
