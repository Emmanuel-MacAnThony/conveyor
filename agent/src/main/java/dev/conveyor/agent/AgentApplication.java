package dev.conveyor.agent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Runs inside every runner pod, next to the customer's container.
 * Claims jobs from the queue, hands each to the customer's code on localhost,
 * keeps the lease alive while it runs, and reports the outcome.
 */
@SpringBootApplication
public class AgentApplication {

    public static void main(String[] args) {
        SpringApplication.run(AgentApplication.class, args);
    }
}
