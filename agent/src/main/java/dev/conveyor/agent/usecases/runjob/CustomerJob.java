package dev.conveyor.agent.usecases.runjob;

/**
 * One job, as the customer's handler receives it.
 *
 * @param payload the customer's input as JSON text. Sent on as JSON, never re-encoded as a
 *                string, so the handler gets back exactly the object its app submitted.
 * @param attempt 1 on the first try. Lets the handler log or behave differently on retries.
 */
public record CustomerJob(String jobId, String type, String payload, int attempt) {
}
