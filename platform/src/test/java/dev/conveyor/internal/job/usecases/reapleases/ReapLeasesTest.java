package dev.conveyor.internal.job.usecases.reapleases;

import dev.conveyor.internal.job.domain.Job;
import dev.conveyor.internal.job.domain.JobId;
import dev.conveyor.internal.job.domain.JobStatus;
import dev.conveyor.internal.job.infra.InMemoryJobStore;
import dev.conveyor.internal.job.usecases.MovableClock;
import dev.conveyor.internal.job.usecases.StoreError;
import dev.conveyor.internal.job.usecases.StoreError.Unavailable;
import dev.conveyor.internal.job.usecases.claimjob.ClaimJob;
import dev.conveyor.internal.job.usecases.claimjob.ClaimJobQuery;
import dev.conveyor.internal.job.usecases.heartbeat.Heartbeat;
import dev.conveyor.internal.job.usecases.heartbeat.HeartbeatCommand;
import dev.conveyor.internal.job.usecases.heartbeat.HeartbeatError.LeaseLost;
import dev.conveyor.internal.job.usecases.reapleases.ReapError.StoreUnavailable;
import dev.conveyor.pkg.Result;
import dev.conveyor.pkg.Result.Err;
import dev.conveyor.pkg.Result.Ok;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Every test for "take back jobs whose lease ran out", in one place:
 * <ul>
 *   <li>{@link Rules}: when a lease counts as expired, and what a reaped job becomes.</li>
 *   <li>{@link Logic}: what ReapLeases asks for and returns. The store is mocked.</li>
 *   <li>{@link Store}: the sweep against the real store: right jobs taken, back of the line,
 *       never in a line twice.</li>
 *   <li>{@link Together}: a worker dies, the reaper takes its job, another worker runs it.</li>
 * </ul>
 */
class ReapLeasesTest {

    private static final Instant NOW = Instant.parse("2027-01-01T10:00:00Z");
    private static final Instant EXPIRY = NOW.plusSeconds(30);
    private static final JobId ID = new JobId("s0-g1-4");

    /** A job on its {@code attempts}-th try of 3, leased until EXPIRY. */
    private static Job leased(int attempts) {
        return new Job(ID, "demo", Optional.empty(), "hash", "hash", "{}",
                JobStatus.LEASED, attempts, 3, attempts, Optional.of(EXPIRY),
                Optional.empty(), Optional.empty(), Optional.empty(), 1, NOW);
    }

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    class Rules {

        @Test
        void aLeaseBeforeItsExpiryHasNotExpired() {
            assertThat(leased(1).leaseExpired(EXPIRY.minusSeconds(1))).isFalse();
        }

        // Same instant the heartbeat starts refusing, so a job is never both alive and reapable.
        @Test
        void aLeaseAtItsExactExpiryHasExpired() {
            assertThat(leased(1).leaseExpired(EXPIRY)).isTrue();
        }

        @Test
        void aLeaseAfterItsExpiryHasExpired() {
            assertThat(leased(1).leaseExpired(EXPIRY.plusSeconds(1))).isTrue();
        }

        @Test
        void aJobThatIsNotLeasedHasNoLeaseToExpire() {
            Job queued = Job.queued(ID, "demo", Optional.empty(), "hash", "hash", "{}", 3, NOW);

            assertThat(queued.leaseExpired(EXPIRY.plusSeconds(1))).isFalse();
        }

        // The attempt was used up at claim, so it stays used: the worker died on it.
        @Test
        void withAttemptsLeftItGoesBackToQueuedKeepingItsCounts() {
            Job reaped = leased(1).reaped();

            assertThat(reaped.status()).isEqualTo(JobStatus.QUEUED);
            assertThat(reaped.leaseExpiresAt()).isEmpty();
            assertThat(reaped.attempts()).isEqualTo(1);
            assertThat(reaped.leaseNumber()).isEqualTo(1);
        }

        // A job that kills its worker every time stops here instead of cycling forever.
        @Test
        void onItsLastAttemptItFails() {
            Job reaped = leased(3).reaped();

            assertThat(reaped.status()).isEqualTo(JobStatus.FAILED);
            assertThat(reaped.leaseExpiresAt()).isEmpty();
            assertThat(reaped.attempts()).isEqualTo(3);
        }

        // Only an expired lease gets reaped; reaching here with anything else is our bug.
        @Test
        void reapingAJobThatIsNotLeasedIsABug() {
            Job queued = Job.queued(ID, "demo", Optional.empty(), "hash", "hash", "{}", 3, NOW);

            assertThatThrownBy(queued::reaped).isInstanceOf(IllegalStateException.class);
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    @ExtendWith(MockitoExtension.class)
    class Logic {

        private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

        @Mock
        private ReapLeasesStore store;

        // Expiry is judged by the queue's clock, the same one that set the lease.
        @Test
        void sweepsWithTheQueuesClock() {
            when(store.reapExpired(NOW)).thenReturn(Result.ok(new Reaped(0, 0, 0)));

            new ReapLeases(store, CLOCK).reap();

            verify(store).reapExpired(NOW);
        }

        @Test
        void returnsWhatTheSweepDid() {
            when(store.reapExpired(NOW)).thenReturn(Result.ok(new Reaped(2, 1, 0)));

            assertThat(new ReapLeases(store, CLOCK).reap()).isEqualTo(Result.ok(new Reaped(2, 1, 0)));
        }

        @Test
        void storeFailureIsStoreUnavailable() {
            when(store.reapExpired(NOW)).thenReturn(Result.err(new Unavailable("disk read failed")));

            assertThat(new ReapLeases(store, CLOCK).reap())
                    .isEqualTo(Result.err(new StoreUnavailable("disk read failed")));
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    class Store {

        private final InMemoryJobStore store = new InMemoryJobStore(0, 1);

        @Test
        void anExpiredJobWithAttemptsLeftCanBeClaimedAgain() {
            Job job = submit(3);
            claim(EXPIRY);

            assertThat(reap(EXPIRY)).isEqualTo(new Reaped(1, 0, 0));

            Job again = claim(EXPIRY.plusSeconds(30)).orElseThrow();
            assertThat(again.id()).isEqualTo(job.id());
            assertThat(again.leaseNumber()).isEqualTo(2);     // the dead worker's lease 1 is void
            assertThat(again.attempts()).isEqualTo(2);
        }

        // Jobs that waited patiently aren't pushed back by one that was already tried.
        @Test
        void aReapedJobGoesToTheBackOfTheLine() {
            Job first = submit(3);
            claim(EXPIRY);
            Job waiting = submit(3);

            reap(EXPIRY);

            assertThat(claim(EXPIRY.plusSeconds(30)).orElseThrow().id()).isEqualTo(waiting.id());
            assertThat(claim(EXPIRY.plusSeconds(30)).orElseThrow().id()).isEqualTo(first.id());
        }

        @Test
        void anExpiredJobOnItsLastAttemptFailsAndIsNotClaimable() {
            Job job = submit(1);
            claim(EXPIRY);

            assertThat(reap(EXPIRY)).isEqualTo(new Reaped(0, 1, 0));

            assertThat(stored(job.id()).status()).isEqualTo(JobStatus.FAILED);
            assertThat(claim(EXPIRY.plusSeconds(30))).isEmpty();
        }

        @Test
        void aLeaseThatHasNotExpiredIsLeftAlone() {
            Job job = submit(3);
            Job leased = claim(EXPIRY).orElseThrow();

            assertThat(reap(EXPIRY.minusSeconds(1))).isEqualTo(new Reaped(0, 0, 0));
            assertThat(stored(job.id())).isEqualTo(leased);
        }

        // A waiting job is already in its line; adding it again would hand it to two workers.
        @Test
        void aWaitingJobIsNotAddedToItsLineAgain() {
            submit(3);

            assertThat(reap(EXPIRY)).isEqualTo(new Reaped(0, 0, 0));

            assertThat(claim(EXPIRY)).isPresent();
            assertThat(claim(EXPIRY)).isEmpty();
        }

        // The second sweep finds the job QUEUED, not LEASED, so it's not taken back twice.
        @Test
        void sweepingTwiceTakesAJobBackOnce() {
            submit(3);
            claim(EXPIRY);

            reap(EXPIRY);
            assertThat(reap(EXPIRY.plusSeconds(10))).isEqualTo(new Reaped(0, 0, 0));

            assertThat(claim(EXPIRY.plusSeconds(30))).isPresent();
            assertThat(claim(EXPIRY.plusSeconds(30))).isEmpty();
        }

        @Test
        void countsEveryJobTakenBack() {
            submit(3);
            submit(3);
            submit(1);
            claim(EXPIRY);
            claim(EXPIRY);
            claim(EXPIRY);

            assertThat(reap(EXPIRY)).isEqualTo(new Reaped(2, 1, 0));
        }

        private Job submit(int maxAttempts) {
            Job job = Job.queued(store.nextId(), "demo", Optional.empty(), "hash", "hash", "{}", maxAttempts, NOW);
            store.insert(job);
            return job;
        }

        private Optional<Job> claim(Instant leaseExpiresAt) {
            return switch (store.claimNext("demo", "hash", leaseExpiresAt)) {
                case Ok(Optional<Job> job) -> job;
                case Err(StoreError error) -> throw new AssertionError("in-memory store failed: " + error);
            };
        }

        private Reaped reap(Instant now) {
            return switch (store.reapExpired(now)) {
                case Ok(Reaped reaped) -> reaped;
                case Err(StoreError error) -> throw new AssertionError("in-memory store failed: " + error);
            };
        }

        private Job stored(JobId id) {
            return switch (store.get(id)) {
                case Ok(Optional<Job> job) -> job.orElseThrow();
                case Err(StoreError error) -> throw new AssertionError("in-memory store failed: " + error);
            };
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────
    /** The sweep's second job: putting jobs whose retry wait is over back in the line. */
    @Nested
    class Retries {

        private static final Instant RETRY_AT = NOW.plusSeconds(15);

        private final InMemoryJobStore store = new InMemoryJobStore(0, 1);

        @Test
        void aRetryNotYetDueStaysWaiting() {
            Job job = waitingToRetry();

            assertThat(reap(RETRY_AT.minusSeconds(1))).isEqualTo(new Reaped(0, 0, 0));
            assertThat(stored(job.id()).status()).isEqualTo(JobStatus.RETRY_WAIT);
            assertThat(claim()).isEmpty();
        }

        @Test
        void aDueRetryGoesBackInTheLine() {
            Job job = waitingToRetry();

            assertThat(reap(RETRY_AT)).isEqualTo(new Reaped(0, 0, 1));

            assertThat(stored(job.id()).status()).isEqualTo(JobStatus.QUEUED);
            assertThat(claim().orElseThrow().id()).isEqualTo(job.id());
        }

        // Jobs that waited patiently aren't pushed back by one coming back from a retry.
        @Test
        void aDueRetryGoesToTheBackOfTheLine() {
            Job retrying = waitingToRetry();
            Job waiting = submit();

            reap(RETRY_AT);

            assertThat(claim().orElseThrow().id()).isEqualTo(waiting.id());
            assertThat(claim().orElseThrow().id()).isEqualTo(retrying.id());
        }

        @Test
        void sweepingTwicePutsARetryBackOnce() {
            waitingToRetry();

            reap(RETRY_AT);
            assertThat(reap(RETRY_AT.plusSeconds(10))).isEqualTo(new Reaped(0, 0, 0));

            assertThat(claim()).isPresent();
            assertThat(claim()).isEmpty();
        }

        /** A job claimed, then reported "try again" with its retry due at RETRY_AT. */
        private Job waitingToRetry() {
            submit();
            Job claimed = claim().orElseThrow();
            store.record(claimed.id(), "demo", claimed.leaseNumber(), NOW.plusSeconds(1),
                    job -> job.retryLater("handler returned 503", RETRY_AT));
            return claimed;
        }

        private Job submit() {
            Job job = Job.queued(store.nextId(), "demo", Optional.empty(), "hash", "hash", "{}", 3, NOW);
            store.insert(job);
            return job;
        }

        private Optional<Job> claim() {
            return switch (store.claimNext("demo", "hash", NOW.plusSeconds(3600))) {
                case Ok(Optional<Job> job) -> job;
                case Err(StoreError error) -> throw new AssertionError("in-memory store failed: " + error);
            };
        }

        private Reaped reap(Instant now) {
            return switch (store.reapExpired(now)) {
                case Ok(Reaped reaped) -> reaped;
                case Err(StoreError error) -> throw new AssertionError("in-memory store failed: " + error);
            };
        }

        private Job stored(JobId id) {
            return switch (store.get(id)) {
                case Ok(Optional<Job> job) -> job.orElseThrow();
                case Err(StoreError error) -> throw new AssertionError("in-memory store failed: " + error);
            };
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    class Together {

        private final MovableClock clock = new MovableClock(NOW);
        private final InMemoryJobStore store = new InMemoryJobStore(0, 1);
        private final ClaimJob claimJob = new ClaimJob(store, clock);
        private final Heartbeat heartbeat = new Heartbeat(store, clock);
        private final ReapLeases reaper = new ReapLeases(store, clock);

        // The whole story: worker A dies, the reaper takes the job, worker B gets it, and A
        // waking up later can't touch it.
        @Test
        void aDeadWorkersJobGoesToTheNextWorker() {
            submit(3);
            Job a = claim().orElseThrow();                              // worker A, lease 1, then silence

            clock.set(NOW.plusSeconds(30));
            assertThat(reaper.reap()).isEqualTo(Result.ok(new Reaped(1, 0, 0)));

            Job b = claim().orElseThrow();                              // worker B, lease 2
            assertThat(b.id()).isEqualTo(a.id());

            clock.set(NOW.plusSeconds(35));
            assertThat(heartbeat.beat(new HeartbeatCommand("demo", a.id(), 1)))
                    .isEqualTo(Result.err(new LeaseLost("lease 1 is not the current lease (2)")));
            assertThat(heartbeat.beat(new HeartbeatCommand("demo", b.id(), 2))).isInstanceOf(Ok.class);
        }

        // Sweeps every 10 s never take a job from a worker that keeps heartbeating.
        @Test
        void aHeartbeatingWorkerKeepsItsJob() {
            submit(3);
            Job job = claim().orElseThrow();

            for (int second = 10; second <= 120; second += 10) {
                clock.set(NOW.plusSeconds(second));
                heartbeat.beat(new HeartbeatCommand("demo", job.id(), 1));
                assertThat(reaper.reap()).as("sweep at %ds", second).isEqualTo(Result.ok(new Reaped(0, 0, 0)));
            }
        }

        // A job that kills every worker: claimed, dies, reaped, three times, then FAILED.
        @Test
        void aJobThatKillsEveryWorkerFailsAfterItsLastAttempt() {
            submit(3);

            for (int attempt = 1; attempt <= 3; attempt++) {
                claim().orElseThrow();
                clock.set(clock.instant().plusSeconds(30));
                Reaped expected = attempt < 3 ? new Reaped(1, 0, 0) : new Reaped(0, 1, 0);
                assertThat(reaper.reap()).as("sweep after attempt %d", attempt).isEqualTo(Result.ok(expected));
            }

            assertThat(claim()).isEmpty();
        }

        private void submit(int maxAttempts) {
            store.insert(Job.queued(store.nextId(), "demo", Optional.empty(), "hash", "hash", "{}", maxAttempts, NOW));
        }

        private Optional<Job> claim() {
            return switch (claimJob.claim(new ClaimJobQuery("demo", "hash"))) {
                case Ok(Optional<Job> job) -> job;
                case Err(var error) -> throw new AssertionError("claim failed: " + error);
            };
        }
    }
}
