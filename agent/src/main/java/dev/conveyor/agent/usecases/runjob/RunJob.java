package dev.conveyor.agent.usecases.runjob;

import dev.conveyor.agent.pkg.Result.Err;
import dev.conveyor.agent.pkg.Result.Ok;
import dev.conveyor.agent.usecases.runjob.Customer.CallError.BodyTooLarge;
import dev.conveyor.agent.usecases.runjob.Customer.CallError.TimedOut;
import dev.conveyor.agent.usecases.runjob.Customer.CallError.Unreachable;
import dev.conveyor.agent.usecases.runjob.Customer.Reply;
import dev.conveyor.agent.usecases.runjob.Outcome.Permanent;
import dev.conveyor.agent.usecases.runjob.Outcome.Succeeded;
import dev.conveyor.agent.usecases.runjob.Outcome.TryAgain;

/** Sends one job to the customer's handler and decides what its answer means. */
public class RunJob {

    private final Customer customer;

    public RunJob(Customer customer) {
        this.customer = customer;
    }

    public Outcome run(CustomerJob job) {
        // Every answer, and every way of not answering, is listed. A new CallError stops
        // this compiling until someone decides what it means.
        return switch (customer.send(job)) {
            case Ok(Reply reply) -> meaningOf(reply);
            case Err(TimedOut _) -> new TryAgain("no answer in time");
            case Err(Unreachable unreachable) -> new TryAgain("customer not reachable: " + unreachable.reason());
            // Same code, same input, same oversized result: a retry can't help.
            case Err(BodyTooLarge _) ->
                    new Permanent("result over " + Customer.MAX_RESULT_BYTES / 1024 + " KB");
        };
    }

    /**
     * The contract: 200 is success, 422 is "don't retry", anything else might be temporary
     * (a bad deploy, a dependency down) and is retried, bounded by max attempts.
     */
    private static Outcome meaningOf(Reply reply) {
        return switch (reply.status()) {
            case 200 -> new Succeeded(reply.body());
            // The reason ends up in the customer's failure webhook, so never leave it empty.
            case 422 -> new Permanent(reply.body().isBlank() ? "no reason given" : reply.body());
            default -> new TryAgain("customer answered " + reply.status());
        };
    }
}
