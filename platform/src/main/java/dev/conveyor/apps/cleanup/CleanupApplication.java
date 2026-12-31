package dev.conveyor.apps.cleanup;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Runs on a schedule, deletes old finished jobs, then exits. Failed jobs are kept longer for re-runs.
 *
 * <p>Scans only its own package for now. Each milestone adds the internal packages
 * this role needs, so a pod starts its own piece and nothing else.
 */
@SpringBootApplication
public class CleanupApplication {

    public static void main(String[] args) {
        SpringApplication.run(CleanupApplication.class, args);
    }
}
