package dev.conveyor.internal.job.usecases.submitjob;

import dev.conveyor.internal.job.domain.JobId;
import dev.conveyor.internal.job.usecases.StoreError;
import dev.conveyor.pkg.Result;

/**
 * Where the api sends a checked job: the queue, which gives it an id and stores it. An
 * interface, so SubmitJob doesn't know the queue is across the network (in production) or
 * a mock (in its tests).
 */
public interface SubmitJobQueue {

    /**
     * Hands the job to the queue. Err only when the queue can't be reached or can't store;
     * a taken key is a normal answer.
     */
    Result<Answer, StoreError> enqueue(SubmitJobCommand command);

    sealed interface Answer {
        /** Stored as a new job. */
        record Created(JobId id) implements Answer {}

        /** Same key, same request: the original job. */
        record Existing(JobId id) implements Answer {}

        /** Same key, different request: nothing stored. */
        record KeyReused() implements Answer {}
    }
}
