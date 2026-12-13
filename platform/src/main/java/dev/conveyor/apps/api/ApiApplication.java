package dev.conveyor.apps.api;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * The front door: checks API keys, takes jobs, picks the shard, replies 202; registers functions.
 *
 * <p>Scans only its own package for now. Each chapter adds the internal packages
 * this role needs, so a pod starts its own piece and nothing else.
 */
@SpringBootApplication
public class ApiApplication {

    public static void main(String[] args) {
        SpringApplication.run(ApiApplication.class, args);
    }
}
