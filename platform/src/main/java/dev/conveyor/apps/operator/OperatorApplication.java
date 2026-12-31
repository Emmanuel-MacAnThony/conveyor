package dev.conveyor.apps.operator;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Later: turns a Function resource into runner pods, scaling and limits.
 *
 * <p>Scans only its own package for now. Each milestone adds the internal packages
 * this role needs, so a pod starts its own piece and nothing else.
 */
@SpringBootApplication
public class OperatorApplication {

    public static void main(String[] args) {
        SpringApplication.run(OperatorApplication.class, args);
    }
}
