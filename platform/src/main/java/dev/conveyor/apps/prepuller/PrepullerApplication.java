package dev.conveyor.apps.prepuller;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Runs on every node and downloads customers' images ahead of time, so runner pods start fast.
 *
 * <p>Scans only its own package for now. Each milestone adds the internal packages
 * this role needs, so a pod starts its own piece and nothing else.
 */
@SpringBootApplication
public class PrepullerApplication {

    public static void main(String[] args) {
        SpringApplication.run(PrepullerApplication.class, args);
    }
}
