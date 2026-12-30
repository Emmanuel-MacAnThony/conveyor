package dev.conveyor.internal.job.infra;

import dev.conveyor.internal.job.domain.Job;
import dev.conveyor.internal.job.domain.JobId;
import dev.conveyor.internal.job.usecases.StoreError;
import dev.conveyor.internal.job.usecases.getjob.GetJobStore;
import dev.conveyor.internal.job.usecases.submitjob.SubmitJobStore;
import dev.conveyor.pkg.Result;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One shard held in memory. Everything is lost on restart, which is fine until ch 6
 * replaces it with the shard's log file on disk.
 *
 * <p>Implements each use case's store interface as those use cases arrive.
 */
public class InMemoryJobStore implements SubmitJobStore, GetJobStore {

    /** Keys are scoped per account, so the lookup is by both. */
    private record AccountKey(String account, String key) {}

    private final int shard;
    private final long generation;
    private final AtomicLong sequence = new AtomicLong();
    private final ConcurrentMap<JobId, Job> jobs = new ConcurrentHashMap<>();
    private final ConcurrentMap<AccountKey, Job> jobsByKey = new ConcurrentHashMap<>();

    public InMemoryJobStore(int shard, long generation) {
        this.shard = shard;
        this.generation = generation;
    }

    @Override
    public JobId nextId() {
        return JobId.of(shard, generation, sequence.incrementAndGet());
    }

    /** Memory can't be "down", so this store never returns Err. The disk store in ch 6 will. */
    @Override
    public Result<InsertResult, StoreError> insert(Job job) {
        if (job.idempotencyKey().isEmpty()) {
            jobs.put(job.id(), job);
            return Result.ok(new InsertResult.Inserted());
        }

        // computeIfAbsent is the atomic step: for one key, only one caller's function runs,
        // and every other caller waits for it and then gets the job it stored. The job is
        // added to `jobs` inside that step, so a caller told "Duplicate" can always read it.
        AccountKey accountKey = new AccountKey(job.account(), job.idempotencyKey().get());
        Job owner = jobsByKey.computeIfAbsent(accountKey, unused -> {
            jobs.put(job.id(), job);
            return job;
        });

        InsertResult outcome = owner.id().equals(job.id())
                ? new InsertResult.Inserted()
                : new InsertResult.Duplicate(owner);
        return Result.ok(outcome);
    }

    @Override
    public Result<Optional<Job>, StoreError> get(JobId id) {
        return Result.ok(Optional.ofNullable(jobs.get(id)));
    }
}
