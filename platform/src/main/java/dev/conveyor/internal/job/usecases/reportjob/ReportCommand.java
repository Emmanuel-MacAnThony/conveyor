package dev.conveyor.internal.job.usecases.reportjob;

import dev.conveyor.internal.job.domain.JobId;

/**
 * @param leaseNumber the lease the worker got at claim. A report on any other lease is from a
 *                    worker that already lost the job, and is refused.
 */
public record ReportCommand(String account, JobId jobId, long leaseNumber, Report report) {}
