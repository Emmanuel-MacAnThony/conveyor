package dev.conveyor.apps.reaper;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Requeues jobs whose lease expired and releases retries whose wait is over.
 *
 * <p>Scans only its own package for now. Each milestone adds the internal packages
 * this role needs, so a pod starts its own piece and nothing else.
 */
@SpringBootApplication
public class ReaperApplication {

    public static void main(String[] args) {
        SpringApplication.run(ReaperApplication.class, args);
    }
}
