package dev.conveyor.apps.api;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * The front door: checks API keys, takes jobs, picks the shard, replies 202; registers functions.
 *
 * <p>Scans only the packages this role needs, so a pod starts its own piece and nothing
 * else: its own wiring, and the REST handlers. Each milestone adds what the api newly needs.
 * Use cases aren't scanned; ApiWiring builds them.
 */
@SpringBootApplication(scanBasePackages = {
        "dev.conveyor.apps.api",
        "dev.conveyor.internal.api.rest.common",
        "dev.conveyor.internal.api.rest.jobs"
})
public class ApiApplication {

    public static void main(String[] args) {
        SpringApplication.run(ApiApplication.class, args);
    }
}
