package dev.conveyor.agent;

import dev.conveyor.agent.infra.HttpCustomer;
import dev.conveyor.agent.loop.AgentLoop;
import dev.conveyor.agent.usecases.runjob.RunJob;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Builds the agent's objects and plugs them together. RunJob is plain Java with no Spring,
 * so it's made here with {@code new}; this is the only place that knows its Customer is
 * HTTP to localhost.
 */
@Configuration
@EnableConfigurationProperties(AgentProperties.class)
class AgentWiring {

    @Bean
    HttpCustomer customer(AgentProperties properties) {
        return new HttpCustomer(properties.customerUrl(), properties.timeout());
    }

    @Bean
    RunJob runJob(HttpCustomer customer) {
        return new RunJob(customer);
    }

    @Bean
    AgentLoop agentLoop(RunJob runJob, HttpCustomer customer, AgentProperties properties) {
        return new AgentLoop(runJob, customer, properties);
    }
}
