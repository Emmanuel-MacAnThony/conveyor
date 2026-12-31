package dev.conveyor.agent.loop;

import dev.conveyor.agent.AgentProperties;
import dev.conveyor.agent.infra.HttpCustomer;
import dev.conveyor.agent.usecases.runjob.CustomerJob;
import dev.conveyor.agent.usecases.runjob.Outcome;
import dev.conveyor.agent.usecases.runjob.Outcome.Permanent;
import dev.conveyor.agent.usecases.runjob.Outcome.Succeeded;
import dev.conveyor.agent.usecases.runjob.Outcome.TryAgain;
import dev.conveyor.agent.usecases.runjob.RunJob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * The agent's main loop. For now it sends a made-up job every few seconds and logs the
 * outcome. When the queue exists, "made-up job" becomes "claim a job" and "log it" becomes
 * "report it"; the loop itself stays.
 *
 * <p>SmartLifecycle, so Spring starts it once everything is built and tells it to stop when
 * the pod is shutting down, instead of the JVM killing it mid-job.
 */
public class AgentLoop implements SmartLifecycle {

    private static final Logger LOG = LoggerFactory.getLogger(AgentLoop.class);

    private final RunJob runJob;
    private final HttpCustomer customer;
    private final AgentProperties properties;

    private volatile boolean running;
    private Thread thread;

    public AgentLoop(RunJob runJob, HttpCustomer customer, AgentProperties properties) {
        this.runJob = runJob;
        this.customer = customer;
        this.properties = properties;
    }

    @Override
    public void start() {
        running = true;
        // A normal (non-daemon) thread. The agent has no web server, so this thread is what
        // keeps the JVM alive; without it the process would exit right after start-up.
        thread = Thread.ofPlatform().name("agent-loop").start(this::loop);
    }

    @Override
    public void stop() {
        running = false;
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private void loop() {
        // Both containers start together. Calling before the handler listens would fail
        // only because we were early, so wait for it first.
        if (!customer.waitUntilListening(properties.startupWait())) {
            LOG.error("customer never came up on {} within {}; exiting so the container restarts",
                    properties.customerUrl(), properties.startupWait());
            // Exit with an error instead of waiting forever: kubelet restarts the agent and
            // the problem shows in RESTARTS and these logs, not in a pod that looks healthy.
            System.exit(1);
            return;
        }
        LOG.info("customer is listening on {}", properties.customerUrl());

        long n = 0;
        while (running) {
            n++;
            CustomerJob job = new CustomerJob("demo-" + n, properties.demoType(), properties.demoPayload(), 1);
            log(job, runJob.run(job));
            try {
                Thread.sleep(properties.interval());
            } catch (InterruptedException e) {
                return; // stop() was called
            }
        }
    }

    private static void log(CustomerJob job, Outcome outcome) {
        switch (outcome) {
            case Succeeded succeeded -> LOG.info("job {} succeeded: {}", job.jobId(), succeeded.result());
            case Permanent permanent -> LOG.warn("job {} failed permanently: {}", job.jobId(), permanent.reason());
            case TryAgain tryAgain -> LOG.warn("job {} will be retried: {}", job.jobId(), tryAgain.reason());
        }
    }
}
