package dev.conveyor.internal.job.infra;

import dev.conveyor.internal.job.domain.Job;
import dev.conveyor.internal.job.domain.JobId;
import dev.conveyor.internal.job.domain.JobStatus;
import dev.conveyor.internal.job.usecases.StoreError;
import dev.conveyor.internal.job.usecases.claimjob.ClaimJobStore;
import dev.conveyor.internal.job.usecases.getjob.GetJobStore;
import dev.conveyor.internal.job.usecases.heartbeat.HeartbeatStore;
import dev.conveyor.internal.job.usecases.reapleases.ReapLeasesStore;
import dev.conveyor.internal.job.usecases.reapleases.Reaped;
import dev.conveyor.internal.job.usecases.reportjob.ReportJobStore;
import dev.conveyor.internal.job.usecases.enqueuejob.EnqueueJobStore;
import dev.conveyor.pkg.Result;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

/**
 * One shard held in memory. Everything is lost on restart, which is fine until it is
 * replaced by the shard's log file on disk.
 *
 * <p>Implements each use case's store interface as those use cases arrive.
 */
public class InMemoryJobStore implements EnqueueJobStore, GetJobStore, ClaimJobStore, HeartbeatStore,
        ReapLeasesStore, ReportJobStore {

    /** Keys are scoped per account, so the lookup is by both. */
    private record AccountKey(String account, String key) {}

    private final int shard;
    private final long generation;
    private final AtomicLong sequence = new AtomicLong();
    /**
     * Which line a job waits in. The account is part of it because two customers can both
     * have a function called "hash", and must never get each other's jobs.
     */
    private record FunctionKey(String account, String function) {}

    /** Every job, by id. The job always stays here; claiming only updates it in place. */
    private final ConcurrentMap<JobId, Job> jobs = new ConcurrentHashMap<>();
    /**
     * Idempotency keys, pointing at the job's id. Only the id, never a copy of the job:
     * `jobs` is the one source of truth, so a claim or a reap can't leave a stale copy here.
     */
    private final ConcurrentMap<AccountKey, JobId> jobsByKey = new ConcurrentHashMap<>();
    /**
     * One line of waiting job ids per function, oldest first. poll() takes and removes the
     * front id in one step, so each id goes to exactly one claimer: that single step is
     * what makes claiming safe, with no lock of ours.
     */
    private final ConcurrentMap<FunctionKey, ConcurrentLinkedQueue<JobId>> ready = new ConcurrentHashMap<>();
    /** One signal per line, for claims waiting on it. Bumped every time an id joins that line. */
    private final ConcurrentMap<FunctionKey, LineSignal> signals = new ConcurrentHashMap<>();

    public InMemoryJobStore(int shard, long generation) {
        this.shard = shard;
        this.generation = generation;
    }

    @Override
    public JobId nextId() {
        return JobId.of(shard, generation, sequence.incrementAndGet());
    }

    /** Memory can't be "down", so this store never returns Err. The disk store will. */
    @Override
    public Result<InsertResult, StoreError> insert(Job job) {
        if (job.idempotencyKey().isEmpty()) {
            jobs.put(job.id(), job);
            enqueue(job);
            return Result.ok(new InsertResult.Inserted());
        }

        // computeIfAbsent is the atomic step: for one key, only one caller's function runs,
        // and every other caller waits for it and then gets the id it stored. The job is
        // added to `jobs` inside that step, so a caller told "Duplicate" can always read it.
        AccountKey accountKey = new AccountKey(job.account(), job.idempotencyKey().get());
        JobId ownerId = jobsByKey.computeIfAbsent(accountKey, unused -> {
            jobs.put(job.id(), job);
            return job.id();
        });

        if (!ownerId.equals(job.id())) {
            // A retry of a job we already have: it's already in the line, don't add it again.
            // Always found: the job went into `jobs` before its key went in here.
            return Result.ok(new InsertResult.Duplicate(jobs.get(ownerId)));
        }
        enqueue(job);
        return Result.ok(new InsertResult.Inserted());
    }

    @Override
    public Result<Optional<Job>, StoreError> claimNext(String account, String function, Instant leaseExpiresAt) {
        ConcurrentLinkedQueue<JobId> line = ready.get(new FunctionKey(account, function));
        if (line == null) {
            return Result.ok(Optional.empty());     // this function has never had a job
        }
        // The one step that decides ownership. Two claimers can't both get this id.
        JobId id = line.poll();
        if (id == null) {
            return Result.ok(Optional.empty());     // nothing waiting right now
        }
        // From here the job is ours; this just records it. computeIfPresent updates the job
        // atomically, so a heartbeat or the reaper touching the same job can't interleave.
        Job claimed = jobs.computeIfPresent(id, (unused, job) -> job.claimed(leaseExpiresAt));
        return Result.ok(Optional.ofNullable(claimed));
    }

    @Override
    public long lineVersion(String account, String function) {
        return signal(new FunctionKey(account, function)).current();
    }

    @Override
    public void awaitLineChange(String account, String function, long seenVersion, Duration maxWait) {
        signal(new FunctionKey(account, function)).awaitChange(seenVersion, maxWait);
    }

    @Override
    public Result<Extension, StoreError> extendLease(JobId id, String account, long leaseNumber,
                                                     Instant now, Instant newExpiry) {
        return Result.ok(switch (applyIfHeld(id, account, leaseNumber, now, job -> job.leaseExtendedTo(newExpiry))) {
            case Recording.Recorded recorded -> new Extension.Extended(newExpiry);
            case Recording.Refused refused -> new Extension.Refused(refused.reason());
        });
    }

    @Override
    public Result<Reaped, StoreError> reapExpired(Instant now) {
        int requeued = 0;
        int failed = 0;
        int retried = 0;
        // Checks every job. Fine in memory; the disk store can keep leases and retries sorted
        // by time and look only at the front.
        for (JobId id : jobs.keySet()) {
            // The loop only lists ids; the checks happen inside the atomic step, so no
            // heartbeat or report can change the job between our check and our write.
            AtomicReference<Job> before = new AtomicReference<>();
            Job after = jobs.computeIfPresent(id, (unused, job) -> {
                if (job.leaseExpired(now)) {
                    before.set(job);
                    return job.reaped();
                }
                if (job.retryDue(now)) {
                    before.set(job);
                    return job.requeued();
                }
                return job;
            });
            if (before.get() == null) {
                continue;     // nothing to do for this job
            }

            if (after.status() == JobStatus.QUEUED) {
                // After the update, never inside it: the job must be QUEUED in `jobs` before
                // its id is in a line, or a claimer could take an id whose job isn't waiting.
                enqueue(after);
            }
            // Counted apart because they mean different things: dead workers vs planned retries.
            if (before.get().status() == JobStatus.RETRY_WAIT) {
                retried++;
            } else if (after.status() == JobStatus.QUEUED) {
                requeued++;
            } else {
                failed++;
            }
        }
        return Result.ok(new Reaped(requeued, failed, retried));
    }

    @Override
    public Result<Recording, StoreError> record(JobId id, String account, long leaseNumber, Instant now,
                                                UnaryOperator<Job> change) {
        Recording recording = applyIfHeld(id, account, leaseNumber, now, change);
        // A released job is QUEUED again: back of the line, after the update (see enqueue).
        if (recording instanceof Recording.Recorded(Job job) && job.status() == JobStatus.QUEUED) {
            enqueue(job);
        }
        return Result.ok(recording);
    }

    @Override
    public Result<Optional<Job>, StoreError> get(JobId id) {
        return Result.ok(Optional.ofNullable(jobs.get(id)));
    }

    /**
     * Applies {@code change} only if this account's job is still held on {@code leaseNumber} at
     * {@code now}. Used by heartbeats and reports, which both act for the worker holding a job.
     *
     * <p>Check and change must be one step. Done as read-then-write, the reaper could take the
     * job back between our check and our write, and we'd change a job another worker is about
     * to claim. computeIfPresent runs the whole lambda while holding this job's entry, so
     * nothing else touches the job meanwhile. The lambda can only return the job, so the
     * answer for the caller goes out on the side.
     */
    private Recording applyIfHeld(JobId id, String account, long leaseNumber, Instant now,
                                  UnaryOperator<Job> change) {
        AtomicReference<Recording> answer = new AtomicReference<>(new Recording.Refused("no such job"));
        jobs.computeIfPresent(id, (unused, job) -> {
            if (!job.account().equals(account)) {
                return job;     // another customer's job: answer as if it doesn't exist
            }
            Optional<String> problem = job.leaseProblem(leaseNumber, now);
            if (problem.isPresent()) {
                answer.set(new Recording.Refused(problem.get()));
                return job;
            }
            Job changed = change.apply(job);
            answer.set(new Recording.Recorded(changed));
            return changed;
        });
        return answer.get();
    }

    /**
     * Puts a saved job at the back of its function's line. Always called after the job is in
     * {@code jobs}, so any id a claimer takes from a line has a job behind it.
     */
    private void enqueue(Job job) {
        FunctionKey key = new FunctionKey(job.account(), job.function());
        ready.computeIfAbsent(key, unused -> new ConcurrentLinkedQueue<>()).add(job.id());
        // After the add, never before: a claimer woken by the bump must find the id there.
        // Every way into a line (submit, release, reap, retry) comes through here, so every
        // one wakes waiting claims.
        signal(key).bump();
    }

    private LineSignal signal(FunctionKey key) {
        return signals.computeIfAbsent(key, unused -> new LineSignal());
    }
}
