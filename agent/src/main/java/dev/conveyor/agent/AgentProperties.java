package dev.conveyor.agent;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.net.URI;
import java.time.Duration;

/**
 * The agent's settings. Each can be set by env var in the pod, e.g. AGENT_INTERVAL=5s.
 *
 * @param customerUrl  where the handler listens. localhost, because both containers share
 *                     the pod's network.
 * @param timeout      how long one job may take before we give up and retry it
 * @param startupWait  how long to wait for the handler to start listening before giving up
 * @param interval     how often to send the demo job (until jobs come from the queue)
 * @param demoType     the demo job's type
 * @param demoPayload  the demo job's payload, as JSON
 */
@ConfigurationProperties(prefix = "agent")
public record AgentProperties(
        @DefaultValue("http://localhost:8080") URI customerUrl,
        @DefaultValue("30s") Duration timeout,
        @DefaultValue("60s") Duration startupWait,
        @DefaultValue("10s") Duration interval,
        @DefaultValue("hash") String demoType,
        @DefaultValue("{\"text\":\"hello\"}") String demoPayload) {
}
