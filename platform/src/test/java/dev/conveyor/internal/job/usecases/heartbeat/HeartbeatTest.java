package dev.conveyor.internal.job.usecases.heartbeat;

import dev.conveyor.internal.job.domain.Job;
import dev.conveyor.internal.job.domain.JobId;
import dev.conveyor.internal.job.domain.JobStatus;
import dev.conveyor.internal.job.infra.InMemoryJobStore;
import dev.conveyor.internal.job.usecases.StoreError;
import dev.conveyor.internal.job.usecases.StoreError.Unavailable;
import dev.conveyor.internal.job.usecases.claimjob.ClaimJob;
import dev.conveyor.internal.job.usecases.claimjob.ClaimJobQuery;
import dev.conveyor.internal.job.usecases.heartbeat.HeartbeatError.LeaseLost;
import dev.conveyor.internal.job.usecases.heartbeat.HeartbeatError.StoreUnavailable;
import dev.conveyor.internal.job.usecases.heartbeat.HeartbeatStore.Extension;
import dev.conveyor.internal.job.usecases.heartbeat.HeartbeatStore.Extension.Extended;
import dev.conveyor.internal.job.usecases.heartbeat.HeartbeatStore.Extension.Refused;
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
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Every test for "a worker heartbeats its job", in one place:
 * <ul>
 *   <li>{@link Rules}: the four checks, on the Job itself.</li>
 *   <li>{@link Logic}: what Heartbeat asks for and returns. The store is mocked.</li>
 *   <li>{@link Store}: check-and-extend against the real store.</li>
 *   <li>{@link Together}: heartbeats keeping a long job's lease alive, with a clock we move.</li>
 * </ul>
 */
class HeartbeatTest {

    private static final Instant NOW = Instant.parse("2027-01-01T10:00:00Z");
    private static final Instant EXPIRY = NOW.plusSeconds(30);
    private static final JobId ID = new JobId("s0-g1-4");

    /** A job leased with lease #1 until EXPIRY. */
    private static Job leased() {
        return new Job(ID, "demo", Optional.empty(), "hash", "hash", "{}",
                JobStatus.LEASED, 1, 5, 1, Optional.of(EXPIRY), 1, NOW);
    }

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    class Rules {

        @Test
        void theCurrentLeaseBeforeItsExpiryIsValid() {
            assertThat(leased().leaseProblem(1, EXPIRY.minusSeconds(1))).isEmpty();
        }

        @Test
        void aJobThatIsNotLeasedIsRefused() {
            Job queued = Job.queued(ID, "demo", Optional.empty(), "hash", "hash", "{}", 5, NOW);

            assertThat(queued.leaseProblem(0, NOW)).contains("job is QUEUED, not leased");
        }

        // The frozen worker that woke up: its lease was replaced by a newer one.
        @Test
        void anOldLeaseNumberIsRefused() {
            Job reclaimed = new Job(ID, "demo", Optional.empty(), "hash", "hash", "{}",
                    JobStatus.LEASED, 2, 5, 2, Optional.of(EXPIRY), 1, NOW);

            assertThat(reclaimed.leaseProblem(1, NOW)).contains("lease 1 is not the current lease (2)");
        }

        // Expired means expired, even if the reaper hasn't taken the job back yet.
        @Test
        void aHeartbeatAfterTheExpiryIsRefused() {
            assertThat(leased().leaseProblem(1, EXPIRY.plusSeconds(1)))
                    .contains("lease expired at " + EXPIRY);
        }

        // At the exact expiry instant the lease is already over: "before the expiry" is strict.
        @Test
        void aHeartbeatAtTheExactExpiryIsRefused() {
            assertThat(leased().leaseProblem(1, EXPIRY)).contains("lease expired at " + EXPIRY);
        }

        @Test
        void extendingChangesOnlyTheExpiry() {
            Instant later = EXPIRY.plusSeconds(20);

            Job extended = leased().leaseExtendedTo(later);

            assertThat(extended.leaseExpiresAt()).contains(later);
            assertThat(extended).usingRecursiveComparison().ignoringFields("leaseExpiresAt").isEqualTo(leased());
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    @ExtendWith(MockitoExtension.class)
    class Logic {

        private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
        private static final HeartbeatCommand COMMAND = new HeartbeatCommand("demo", ID, 1);

        @Mock
        private HeartbeatStore store;

        private Heartbeat heartbeat() {
            return new Heartbeat(store, CLOCK);
        }

        // Checked against now, extended to now + the lease length: both on the queue's clock.
        @Test
        void asksToExtendToNowPlusTheLeaseLength() {
            Instant newExpiry = NOW.plus(ClaimJob.LEASE_LENGTH);
            when(store.extendLease(ID, "demo", 1, NOW, newExpiry)).thenReturn(Result.ok(new Extended(newExpiry)));

            heartbeat().beat(COMMAND);

            verify(store).extendLease(ID, "demo", 1, NOW, newExpiry);
        }

        @Test
        void extendedReturnsTheNewExpiry() {
            Instant newExpiry = NOW.plus(ClaimJob.LEASE_LENGTH);
            when(store.extendLease(ID, "demo", 1, NOW, newExpiry)).thenReturn(Result.ok(new Extended(newExpiry)));

            assertThat(heartbeat().beat(COMMAND)).isEqualTo(Result.ok(newExpiry));
        }

        @Test
        void refusedIsLeaseLostWithTheReason() {
            Instant newExpiry = NOW.plus(ClaimJob.LEASE_LENGTH);
            when(store.extendLease(ID, "demo", 1, NOW, newExpiry))
                    .thenReturn(Result.ok(new Refused("lease expired at " + EXPIRY)));

            assertThat(heartbeat().beat(COMMAND)).isEqualTo(Result.err(new LeaseLost("lease expired at " + EXPIRY)));
        }

        // Not "lease lost": the worker still owns the job and should simply try again.
        @Test
        void storeFailureIsStoreUnavailable() {
            Instant newExpiry = NOW.plus(ClaimJob.LEASE_LENGTH);
            when(store.extendLease(ID, "demo", 1, NOW, newExpiry))
                    .thenReturn(Result.err(new Unavailable("disk read failed")));

            assertThat(heartbeat().beat(COMMAND)).isEqualTo(Result.err(new StoreUnavailable("disk read failed")));
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    class Store {

        private final InMemoryJobStore store = new InMemoryJobStore(0, 1);

        @Test
        void aValidHeartbeatMovesTheExpiryInTheStore() {
            Job job = submitAndClaim();
            Instant newExpiry = EXPIRY.plusSeconds(10);

            assertThat(extend(job.id(), "demo", 1, NOW.plusSeconds(10), newExpiry)).isEqualTo(new Extended(newExpiry));
            assertThat(stored(job.id()).leaseExpiresAt()).contains(newExpiry);
        }

        @Test
        void anUnknownJobIsRefused() {
            assertThat(extend(new JobId("s0-g1-999"), "demo", 1, NOW, EXPIRY)).isEqualTo(new Refused("no such job"));
        }

        // Same answer as unknown: a worker can't keep another customer's job alive, or learn it exists.
        @Test
        void anotherAccountsJobIsRefusedAsUnknown() {
            Job job = submitAndClaim();

            assertThat(extend(job.id(), "acme", 1, NOW, EXPIRY)).isEqualTo(new Refused("no such job"));
        }

        @Test
        void aRefusedHeartbeatChangesNothing() {
            Job job = submitAndClaim();

            extend(job.id(), "demo", 7, NOW.plusSeconds(10), EXPIRY.plusSeconds(10));     // wrong lease
            extend(job.id(), "demo", 1, EXPIRY.plusSeconds(1), EXPIRY.plusSeconds(31));   // too late

            assertThat(stored(job.id())).isEqualTo(job);
        }

        @Test
        void aHeartbeatAfterTheExpiryIsRefusedEvenBeforeTheReaperRuns() {
            Job job = submitAndClaim();

            assertThat(extend(job.id(), "demo", 1, EXPIRY.plusSeconds(1), EXPIRY.plusSeconds(31)))
                    .isEqualTo(new Refused("lease expired at " + EXPIRY));
        }

        private Job submitAndClaim() {
            Job job = Job.queued(store.nextId(), "demo", Optional.empty(), "hash", "hash", "{}", 5, NOW);
            store.insert(job);
            return switch (store.claimNext("demo", "hash", EXPIRY)) {
                case Ok(Optional<Job> claimed) -> claimed.orElseThrow();
                case Err(StoreError error) -> throw new AssertionError("in-memory store failed: " + error);
            };
        }

        private Extension extend(JobId id, String account, long lease, Instant now, Instant newExpiry) {
            return switch (store.extendLease(id, account, lease, now, newExpiry)) {
                case Ok(Extension extension) -> extension;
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

        // A job far longer than one lease stays owned as long as heartbeats keep coming.
        @Test
        void heartbeatsEvery10SecondsKeepAFiveMinuteJobLeased() {
            Job job = claim();

            for (int second = 10; second <= 300; second += 10) {
                clock.set(NOW.plusSeconds(second));
                Result<Instant, HeartbeatError> beat = heartbeat.beat(new HeartbeatCommand("demo", job.id(), 1));
                assertThat(beat).as("heartbeat at %ds", second).isEqualTo(Result.ok(NOW.plusSeconds(second + 30)));
            }
        }

        // Miss two heartbeats and the third comes too late: 10 s, then silence until 41 s.
        @Test
        void aWorkerSilentForLongerThanTheLeaseLosesTheJob() {
            Job job = claim();
            clock.set(NOW.plusSeconds(10));
            heartbeat.beat(new HeartbeatCommand("demo", job.id(), 1));   // lease now ends at 40 s

            clock.set(NOW.plusSeconds(41));
            Result<Instant, HeartbeatError> late = heartbeat.beat(new HeartbeatCommand("demo", job.id(), 1));

            assertThat(late).isEqualTo(Result.err(new LeaseLost("lease expired at " + NOW.plusSeconds(40))));
        }

        private Job claim() {
            Job job = Job.queued(store.nextId(), "demo", Optional.empty(), "hash", "hash", "{}", 5, NOW);
            store.insert(job);
            return switch (claimJob.claim(new ClaimJobQuery("demo", "hash"))) {
                case Ok(Optional<Job> claimed) -> claimed.orElseThrow();
                case Err(var error) -> throw new AssertionError("claim failed: " + error);
            };
        }
    }

    /** A clock the test moves by hand, so "30 seconds later" takes no real time. */
    static final class MovableClock extends Clock {

        private Instant now;

        MovableClock(Instant now) {
            this.now = now;
        }

        void set(Instant now) {
            this.now = now;
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
