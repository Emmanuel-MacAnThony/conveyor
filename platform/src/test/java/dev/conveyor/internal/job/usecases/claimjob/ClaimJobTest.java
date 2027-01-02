package dev.conveyor.internal.job.usecases.claimjob;

import dev.conveyor.internal.job.domain.Job;
import dev.conveyor.internal.job.domain.JobId;
import dev.conveyor.internal.job.domain.JobStatus;
import dev.conveyor.internal.job.infra.InMemoryJobStore;
import dev.conveyor.internal.job.usecases.StoreError;
import dev.conveyor.internal.job.usecases.StoreError.Unavailable;
import dev.conveyor.internal.job.usecases.claimjob.ClaimError.StoreUnavailable;
import dev.conveyor.internal.job.usecases.getjob.GetJob;
import dev.conveyor.internal.job.usecases.getjob.GetJobQuery;
import dev.conveyor.internal.job.usecases.enqueuejob.EnqueueCommand;
import dev.conveyor.internal.job.usecases.enqueuejob.EnqueueJob;
import dev.conveyor.pkg.Result;
import dev.conveyor.pkg.Result.Err;
import dev.conveyor.pkg.Result.Ok;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Every test for "claim a job", in one place:
 * <ul>
 *   <li>{@link Logic}: what ClaimJob asks for and returns. The store is mocked.</li>
 *   <li>{@link Store}: the guarantee Logic takes on trust (each job handed out exactly
 *       once, oldest first, never to another account), proven against the real store.</li>
 *   <li>{@link LongPoll}: a claim that waits for a job to arrive, against the real store.</li>
 *   <li>{@link Together}: submit, claim and read with the real use cases sharing one store.</li>
 * </ul>
 */
class ClaimJobTest {

    private static final Instant NOW = Instant.parse("2027-01-01T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Instant LEASE_ENDS = NOW.plus(ClaimJob.LEASE_LENGTH);

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    @ExtendWith(MockitoExtension.class)
    class Logic {

        @Mock
        private ClaimJobStore store;

        private ClaimJob claimJob() {
            return new ClaimJob(store, CLOCK);
        }

        // The lease is judged by the queue's clock, never the worker's: worker clocks drift.
        @Test
        void asksForALeaseEnding30SecondsFromNowOnTheQueuesClock() {
            when(store.claimNext("demo", "hash", LEASE_ENDS)).thenReturn(Result.ok(Optional.empty()));

            claimJob().claim(new ClaimJobQuery("demo", "hash"));

            verify(store).claimNext("demo", "hash", LEASE_ENDS);
        }

        @Test
        void returnsTheClaimedJob() {
            Job leased = Job.queued(new JobId("s0-g1-4"), "demo", Optional.empty(), "hash", "hash",
                    "{}", 5, NOW);
            when(store.claimNext("demo", "hash", LEASE_ENDS)).thenReturn(Result.ok(Optional.of(leased)));

            assertThat(claimJob().claim(new ClaimJobQuery("demo", "hash")))
                    .isEqualTo(Result.ok(Optional.of(leased)));
        }

        // Nothing waiting is a normal answer, not an error: the worker just asks again later.
        @Test
        void nothingWaitingIsAnEmptyAnswer() {
            when(store.claimNext("demo", "hash", LEASE_ENDS)).thenReturn(Result.ok(Optional.empty()));

            assertThat(claimJob().claim(new ClaimJobQuery("demo", "hash")))
                    .isEqualTo(Result.ok(Optional.empty()));
        }

        @Test
        void storeFailureIsStoreUnavailable() {
            when(store.claimNext("demo", "hash", LEASE_ENDS))
                    .thenReturn(Result.err(new Unavailable("disk read failed")));

            assertThat(claimJob().claim(new ClaimJobQuery("demo", "hash")))
                    .isEqualTo(Result.err(new StoreUnavailable("disk read failed")));
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    class Store {

        private final InMemoryJobStore store = new InMemoryJobStore(0, 1);

        @Test
        void nothingWaitingGivesNothing() {
            assertThat(claim("demo", "hash")).isEmpty();
        }

        @Test
        void aClaimedJobIsLeasedWithLeaseOneAttemptOneAndTheGivenExpiry() {
            JobId id = submit("demo", "hash");

            Job claimed = claim("demo", "hash").orElseThrow();

            assertThat(claimed.id()).isEqualTo(id);
            assertThat(claimed.status()).isEqualTo(JobStatus.LEASED);
            assertThat(claimed.leaseNumber()).isEqualTo(1);
            assertThat(claimed.attempts()).isEqualTo(1);
            assertThat(claimed.leaseExpiresAt()).contains(LEASE_ENDS);
            // The job in the store is updated too, not just the copy handed back.
            assertThat(stored(id)).isEqualTo(claimed);
        }

        @Test
        void jobsComeOutInTheOrderTheyWereSubmitted() {
            JobId first = submit("demo", "hash");
            JobId second = submit("demo", "hash");
            JobId third = submit("demo", "hash");

            assertThat(List.of(claimedId(), claimedId(), claimedId())).containsExactly(first, second, third);
        }

        @Test
        void aClaimedJobIsNotHandedOutAgain() {
            submit("demo", "hash");

            claim("demo", "hash");

            assertThat(claim("demo", "hash")).isEmpty();
        }

        // Same function name, different customers: a worker must only ever see its own
        // customer's jobs, or one customer's data ends up in another customer's code.
        @Test
        void aWorkerNeverGetsAnotherAccountsJobEvenWithTheSameFunctionName() {
            JobId demosJob = submit("demo", "hash");
            JobId acmesJob = submit("acme", "hash");

            assertThat(claim("acme", "hash").map(Job::id)).contains(acmesJob);
            assertThat(claim("acme", "hash")).isEmpty();
            assertThat(claim("demo", "hash").map(Job::id)).contains(demosJob);
        }

        // A retried submit with the same key is one job, so it must be in the line once.
        @Test
        void aRepeatedIdempotencyKeyPutsTheJobInTheLineOnce() {
            Job original = Job.queued(store.nextId(), "demo", Optional.of("order-1"), "hash", "hash", "{}", 5, NOW);
            Job retry = Job.queued(store.nextId(), "demo", Optional.of("order-1"), "hash", "hash", "{}", 5, NOW);
            store.insert(original);
            store.insert(retry);

            assertThat(claim("demo", "hash").map(Job::id)).contains(original.id());
            assertThat(claim("demo", "hash")).isEmpty();
        }

        // The race this whole design is about: many workers claiming at the same instant.
        // Every job must go to exactly one of them: none twice, none lost.
        @Test
        void fiftyWorkersClaimingAThousandJobsAtOnceGetEachJobExactlyOnce() throws Exception {
            Set<JobId> submitted = new HashSet<>();
            for (int i = 0; i < 1_000; i++) {
                submitted.add(submit("demo", "hash"));
            }
            ConcurrentLinkedQueue<JobId> handedOut = new ConcurrentLinkedQueue<>();
            CountDownLatch startTogether = new CountDownLatch(1);

            try (ExecutorService workers = Executors.newFixedThreadPool(50)) {
                for (int w = 0; w < 50; w++) {
                    workers.submit(() -> {
                        startTogether.await();
                        for (Optional<Job> job = claim("demo", "hash"); job.isPresent(); job = claim("demo", "hash")) {
                            handedOut.add(job.get().id());
                        }
                        return null;
                    });
                }
                startTogether.countDown();
                workers.shutdown();
                assertThat(workers.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
            }

            List<JobId> all = new ArrayList<>(handedOut);
            assertThat(all).hasSize(1_000);                         // none handed out twice
            assertThat(new HashSet<>(all)).isEqualTo(submitted);    // none lost
        }

        private JobId submit(String account, String function) {
            Job job = Job.queued(store.nextId(), account, Optional.empty(), function, "run", "{}", 5, NOW);
            store.insert(job);
            return job.id();
        }

        private Optional<Job> claim(String account, String function) {
            return switch (store.claimNext(account, function, LEASE_ENDS)) {
                case Ok(Optional<Job> job) -> job;
                case Err(StoreError error) -> throw new AssertionError("in-memory store failed: " + error);
            };
        }

        private JobId claimedId() {
            return claim("demo", "hash").orElseThrow().id();
        }

        private Job stored(JobId id) {
            return switch (store.get(id)) {
                case Ok(Optional<Job> job) -> job.orElseThrow();
                case Err(StoreError error) -> throw new AssertionError("in-memory store failed: " + error);
            };
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────
    /**
     * Waiting claims. These use real time, with short waits and generous margins, because
     * waking up on time is exactly what's being tested.
     */
    @Nested
    class LongPoll {

        private static final Duration WAIT = Duration.ofMillis(300);

        private final InMemoryJobStore store = new InMemoryJobStore(0, 1);
        private final ClaimJob claimJob = new ClaimJob(store, CLOCK);

        @Test
        void aJobAlreadyWaitingIsReturnedAtOnce() {
            submit("demo", "hash");
            long start = System.nanoTime();

            assertThat(claimWaiting(WAIT)).isPresent();
            assertThat(millisSince(start)).isLessThan(100);
        }

        // The point of long polling: the job goes out when it arrives, not when the wait ends.
        @Test
        void aJobThatArrivesWhileWaitingIsReturnedStraightAway() {
            submitLater(50, "demo", "hash");
            long start = System.nanoTime();

            assertThat(claimWaiting(Duration.ofSeconds(5))).isPresent();
            assertThat(millisSince(start)).isLessThan(1_000);
        }

        @Test
        void nothingArrivingMeansNothingAtTheLimit() {
            long start = System.nanoTime();

            assertThat(claimWaiting(WAIT)).isEmpty();
            assertThat(millisSince(start)).isGreaterThanOrEqualTo(WAIT.toMillis() - 20);
        }

        // All three wake up; poll() still hands the one job to exactly one of them. The other
        // two go back to waiting and get nothing at the limit.
        @Test
        void threeWaitingAndOneJobGivesItToExactlyOne() throws Exception {
            List<Thread> waiters = new ArrayList<>();
            ConcurrentLinkedQueue<Optional<Job>> answers = new ConcurrentLinkedQueue<>();
            for (int i = 0; i < 3; i++) {
                waiters.add(Thread.startVirtualThread(() -> answers.add(claimWaiting(Duration.ofMillis(600)))));
            }
            submitLater(100, "demo", "hash");

            for (Thread waiter : waiters) {
                waiter.join();
            }
            assertThat(answers).hasSize(3);
            assertThat(answers).filteredOn(Optional::isPresent).hasSize(1);
        }

        // Each line has its own signal: another function's job, or another account's job for
        // a function with the same name, is none of this waiter's business.
        @Test
        void aJobForAnotherFunctionOrAccountDoesNotEndTheWait() {
            submitLater(50, "demo", "email");
            submitLater(50, "acme", "hash");
            long start = System.nanoTime();

            assertThat(claimWaiting(WAIT)).isEmpty();
            assertThat(millisSince(start)).isGreaterThanOrEqualTo(WAIT.toMillis() - 20);
        }

        // Every way back into the line goes through enqueue, so every one ends a wait. Release
        // stands in for all of them (reap and retry use the same path).
        @Test
        void aReleasedJobEndsTheWait() {
            submit("demo", "hash");
            Job held = switch (claimJob.claim(new ClaimJobQuery("demo", "hash"))) {
                case Ok(Optional<Job> job) -> job.orElseThrow();
                case Err(var error) -> throw new AssertionError("claim failed: " + error);
            };
            Thread.startVirtualThread(() -> {
                sleep(50);
                store.record(held.id(), "demo", held.leaseNumber(), NOW.plusSeconds(1), Job::released);
            });

            assertThat(claimWaiting(Duration.ofSeconds(5)).map(Job::id)).contains(held.id());
        }

        // The lost wake-up: a job added after we looked but before we started waiting must
        // not be slept through. The version we saw is already old, so the wait returns at once.
        @Test
        void aJobAddedBeforeTheWaitStartsIsNotSleptThrough() {
            long seen = store.lineVersion("demo", "hash");
            submit("demo", "hash");
            long start = System.nanoTime();

            store.awaitLineChange("demo", "hash", seen, Duration.ofSeconds(5));

            assertThat(millisSince(start)).isLessThan(100);
        }

        private Optional<Job> claimWaiting(Duration wait) {
            return switch (claimJob.claimWaiting(new ClaimJobQuery("demo", "hash"), wait)) {
                case Ok(Optional<Job> job) -> job;
                case Err(var error) -> throw new AssertionError("claim failed: " + error);
            };
        }

        private void submit(String account, String function) {
            store.insert(Job.queued(store.nextId(), account, Optional.empty(), function, function, "{}", 5, NOW));
        }

        private void submitLater(long millis, String account, String function) {
            Thread.startVirtualThread(() -> {
                sleep(millis);
                submit(account, function);
            });
        }

        private static void sleep(long millis) {
            try {
                Thread.sleep(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private static long millisSince(long startNanos) {
            return (System.nanoTime() - startNanos) / 1_000_000;
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    class Together {

        private final InMemoryJobStore store = new InMemoryJobStore(0, 1);
        private final EnqueueJob enqueueJob = new EnqueueJob(store, CLOCK);
        private final ClaimJob claimJob = new ClaimJob(store, CLOCK);
        private final GetJob getJob = new GetJob(store);

        // What the customer sees: after a worker picks the job up, GET shows it running.
        @Test
        void aSubmittedJobCanBeClaimedAndThenReadsAsLeased() {
            JobId id = switch (enqueueJob.enqueue(new EnqueueCommand(
                    "demo", Optional.empty(), "hash", "hash", Optional.of("{\"text\":\"hello\"}")))) {
                case Ok(var enqueued) -> enqueued.id();
                case Err(var error) -> throw new AssertionError("enqueue failed: " + error);
            };

            Result<Optional<Job>, ClaimError> claimed = claimJob.claim(new ClaimJobQuery("demo", "hash"));
            assertThat(claimed).isInstanceOf(Ok.class);
            assertThat(((Ok<Optional<Job>, ClaimError>) claimed).value().map(Job::id)).contains(id);

            Job read = switch (getJob.get(new GetJobQuery("demo", id.value()))) {
                case Ok(Job job) -> job;
                case Err(var error) -> throw new AssertionError("get failed: " + error);
            };
            assertThat(read.status()).isEqualTo(JobStatus.LEASED);
            assertThat(read.attempts()).isEqualTo(1);
        }
    }
}
