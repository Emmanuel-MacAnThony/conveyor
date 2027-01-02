package dev.conveyor.internal.api.rest.queue;

import dev.conveyor.internal.job.domain.JobId;
import dev.conveyor.internal.job.domain.JobStatus;
import dev.conveyor.internal.job.usecases.reportjob.Report;
import dev.conveyor.internal.job.usecases.reportjob.ReportCommand;
import dev.conveyor.internal.job.usecases.reportjob.ReportError.LeaseLost;
import dev.conveyor.internal.job.usecases.reportjob.ReportError.StoreUnavailable;
import dev.conveyor.internal.job.usecases.reportjob.ReportJob;
import dev.conveyor.pkg.Result;
import dev.conveyor.pkg.Result.Err;
import dev.conveyor.pkg.Result.Ok;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Optional;

/** {@code POST /jobs/{id}/report}: the agent says what happened to the job it holds. */
@RestController
class ReportJobController {

    private final ReportJob reportJob;

    ReportJobController(ReportJob reportJob) {
        this.reportJob = reportJob;
    }

    @PostMapping("/jobs/{id}/report")
    ResponseEntity<?> report(@PathVariable("id") String id, @RequestBody QueueWire.ReportRequest request) {
        // Checked before the lease: a malformed report is the agent's bug, whoever holds the job.
        Report report;
        switch (reportOf(request)) {
            case Err(String problem) -> {
                return QueueReplies.error(HttpStatus.BAD_REQUEST, "invalid_report", problem);
            }
            case Ok(Report parsed) -> report = parsed;
        }
        Optional<JobId> jobId = JobId.parse(id);
        if (jobId.isEmpty()) {
            return QueueReplies.leaseLost("no such job");
        }

        return switch (reportJob.report(new ReportCommand(request.account(), jobId.get(), request.leaseNumber(), report))) {
            case Ok(JobStatus status) -> ResponseEntity.ok(new QueueWire.ReportReply(status.name()));
            case Err(LeaseLost lost) -> QueueReplies.leaseLost(lost.reason());
            case Err(StoreUnavailable unavailable) -> QueueReplies.storeUnavailable(unavailable.reason());
        };
    }

    /** The report the JSON describes, or what's wrong with it. */
    private static Result<Report, String> reportOf(QueueWire.ReportRequest request) {
        String outcome = request.outcome() == null ? "" : request.outcome();
        // A failure with no reason leaves the customer guessing why their job failed or waits.
        Optional<String> reason = Optional.ofNullable(request.reason()).filter(text -> !text.isBlank());
        return switch (outcome) {
            case "succeeded" -> request.result() != null
                    ? Result.ok(new Report.Succeeded(request.result()))
                    : Result.err("succeeded needs a result");
            case "permanent" -> reason.isPresent()
                    ? Result.ok(new Report.Permanent(reason.get()))
                    : Result.err("permanent needs a reason");
            case "try_again" -> reason.isPresent()
                    ? Result.ok(new Report.TryAgain(reason.get()))
                    : Result.err("try_again needs a reason");
            case "release" -> Result.ok(new Report.Release());
            default -> Result.err("outcome must be succeeded, permanent, try_again or release");
        };
    }
}
