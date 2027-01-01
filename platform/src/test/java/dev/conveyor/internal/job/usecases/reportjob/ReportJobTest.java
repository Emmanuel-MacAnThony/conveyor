package dev.conveyor.internal.job.usecases.reportjob;

import dev.conveyor.internal.job.domain.Job;
import dev.conveyor.internal.job.domain.JobId;
import dev.conveyor.internal.job.domain.JobStatus;
import dev.conveyor.internal.job.infra.InMemoryJobStore;
import dev.conveyor.internal.job.usecases.MovableClock;
import dev.conveyor.internal.job.usecases.StoreError;
import dev.conveyor.internal.job.usecases.StoreError.Unavailable;
import dev.conveyor.internal.job.usecases.claimjob.ClaimJob;
import dev.conveyor.internal.job.usecases.claimjob.ClaimJobQuery;
import dev.conveyor.internal.job.usecases.reapleases.ReapLeases;
import dev.conveyor.internal.job.usecases.reapleases.Reaped;
import dev.conveyor.internal.job.usecases.reportjob.Report.Permanent;
import dev.conveyor.internal.job.usecases.reportjob.Report.Release;
import dev.conveyor.internal.job.usecases.reportjob.Report.Succeeded;
import dev.conveyor.internal.job.usecases.reportjob.Report.TryAgain;
import dev.conveyor.internal.job.usecases.reportjob.ReportError.LeaseLost;
import dev.conveyor.internal.job.usecases.reportjob.ReportError.StoreUnavailable;
import dev.conveyor.internal.job.usecases.reportjob.ReportJobStore.Recording;
import dev.conveyor.internal.job.usecases.reportjob.ReportJobStore.Recording.Recorded;
import dev.conveyor.internal.job.usecases.reportjob.ReportJobStore.Recording.Refused;
import dev.conveyor.pkg.Result;
import dev.conveyor.pkg.Result.Err;
import dev.conveyor.pkg.Result.Ok;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Every test for "a worker reports what happened", in one place:
 * <ul>
 *   <li>{@link Rules}: what each report does to a job, on the Job itself.</li>
 *   <li>{@link Waits}: the backoff, doubling with jitter.</li>
 *   <li>{@link Logic}: what ReportJob asks for and returns. The store is mocked.</li>
 *   <li>{@link Store}: the lease check and the change as one step, against the real store.</li>
 *   <li>{@link Together}: claim, report, sweep, claim again, with a clock we move.</li>
 * </ul>
 */
class ReportJobTest {

    private static final Instant NOW = Instant.parse("2027-01-01T10:00:00Z");
    private static final Instant EXPIRY = NOW.plusSeconds(30);
    private static final JobId ID = new JobId("s0-g1-4");

    /** A job on its {@code attempts}-th try of 3, held on lease #{@code attempts} until EXPIRY. */
    private static Job leased(int attempts) {
        return new Job(ID, "demo", Optional.empty(), "hash", "hash", "{}",
                JobStatus.LEASED, attempts, 3, attempts, Optional.of(EXPIRY),
                Optional.empty(), Optional.empty(), Optional.empty(), 1, NOW);
    }

    private static Job queued() {
        return Job.queued(ID, "demo", Optional.empty(), "hash", "hash", "{}", 3, NOW);
    }

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    class Rules {

        @Test
        void succeededStoresTheResultAndEndsTheLease() {
            Job done = leased(1).succeeded("{\"hash\":\"ab12\"}");

            assertThat(done.status()).isEqualTo(JobStatus.SUCCEEDED);
            assertThat(done.result()).contains("{\"hash\":\"ab12\"}");
            assertThat(done.leaseExpiresAt()).isEmpty();
            assertThat(done.attempts()).isEqualTo(1);
        }

        @Test
        void failedStoresTheReasonAndEndsTheLease() {
            Job failed = leased(1).failed("amount must be positive");

            assertThat(failed.status()).isEqualTo(JobStatus.FAILED);
            assertThat(failed.lastError()).contains("amount must be positive");
            assertThat(failed.leaseExpiresAt()).isEmpty();
        }

        @Test
        void retryLaterWithAttemptsLeftWaitsUntilTheRetryTime() {
            Instant retryAt = NOW.plusSeconds(10);

            Job waiting = leased(1).retryLater("handler returned 503", retryAt);

            assertThat(waiting.status()).isEqualTo(JobStatus.RETRY_WAIT);
            assertThat(waiting.retryAt()).contains(retryAt);
            assertThat(waiting.lastError()).contains("handler returned 503");
            assertThat(waiting.leaseExpiresAt()).isEmpty();
        }

        // No attempts left to wait for, so it fails now, keeping the last reason.
        @Test
        void retryLaterOnTheLastAttemptFails() {
            Job failed = leased(3).retryLater("handler returned 503", NOW.plusSeconds(40));

            assertThat(failed.status()).isEqualTo(JobStatus.FAILED);
            assertThat(failed.retryAt()).isEmpty();
            assertThat(failed.lastError()).contains("handler returned 503");
        }

        // The job never ran, so the attempt taken at claim doesn't count.
        @Test
        void releasedGoesBackToQueuedWithTheAttemptGivenBack() {
            Job released = leased(2).released();

            assertThat(released.status()).isEqualTo(JobStatus.QUEUED);
            assertThat(released.attempts()).isEqualTo(1);
            assertThat(released.leaseExpiresAt()).isEmpty();
            assertThat(released.leaseNumber()).isEqualTo(2);     // the next claim bumps it
        }

        // A report for a job nobody holds reaching here is our bug: the store checks first.
        @Test
        void reportingOnAJobThatIsNotLeasedIsABug() {
            List<UnaryOperator<Job>> reports = List.of(
                    job -> job.succeeded("{}"),
                    job -> job.failed("x"),
                    job -> job.retryLater("x", NOW),
                    Job::released);

            for (UnaryOperator<Job> report : reports) {
                assertThatThrownBy(() -> report.apply(queued())).isInstanceOf(IllegalStateException.class);
            }
        }

        @Test
        void aRetryIsDueAtItsRetryTimeNotBefore() {
            Job waiting = leased(1).retryLater("503", NOW.plusSeconds(10));

            assertThat(waiting.retryDue(NOW.plusSeconds(9))).isFalse();
            assertThat(waiting.retryDue(NOW.plusSeconds(10))).isTrue();
            assertThat(waiting.retryDue(NOW.plusSeconds(11))).isTrue();
        }

        @Test
        void onlyAWaitingJobHasARetryDue() {
            assertThat(queued().retryDue(NOW.plusSeconds(3600))).isFalse();
            assertThat(leased(1).retryDue(NOW.plusSeconds(3600))).isFalse();
        }

        // The reason stays, so the customer can see why the job is on its second attempt.
        @Test
        void requeuedGoesBackToQueuedKeepingTheLastReason() {
            Job requeued = leased(1).retryLater("503", NOW.plusSeconds(10)).requeued();

            assertThat(requeued.status()).isEqualTo(JobStatus.QUEUED);
            assertThat(requeued.retryAt()).isEmpty();
            assertThat(requeued.lastError()).contains("503");
            assertThat(requeued.attempts()).isEqualTo(1);
        }

        @Test
        void requeuingAJobThatIsNotWaitingIsABug() {
            assertThatThrownBy(() -> leased(1).requeued()).isInstanceOf(IllegalStateException.class);
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    class Waits {

        // Lowest jitter: half of each doubling wait.
        @Test
        void withNoJitterEachWaitIsHalfTheDoublingWait() {
            Backoff backoff = new Backoff(() -> 0.0);

            assertThat(backoff.delayAfter(1)).isEqualTo(Duration.ofSeconds(5));
            assertThat(backoff.delayAfter(2)).isEqualTo(Duration.ofSeconds(10));
            assertThat(backoff.delayAfter(3)).isEqualTo(Duration.ofSeconds(20));
            assertThat(backoff.delayAfter(4)).isEqualTo(Duration.ofSeconds(40));
        }

        // Highest jitter: just under the full doubling wait, never over it.
        @Test
        void withTheMostJitterEachWaitIsJustUnderTheDoublingWait() {
            Backoff backoff = new Backoff(() -> 0.9999);

            assertThat(backoff.delayAfter(1)).isBetween(Duration.ofMillis(9_990), Duration.ofSeconds(10));
            assertThat(backoff.delayAfter(4)).isBetween(Duration.ofMillis(79_990), Duration.ofSeconds(80));
        }

        @Test
        void jitterPicksAPointBetweenHalfAndFull() {
            Backoff backoff = new Backoff(() -> 0.5);

            assertThat(backoff.delayAfter(1)).isEqualTo(Duration.ofMillis(7_500));
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    @ExtendWith(MockitoExtension.class)
    class Logic {

        private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

        @Mock
        private ReportJobStore store;

        private ReportJob reportJob() {
            return new ReportJob(store, CLOCK, new Backoff(() -> 0.0));
        }

        private static ReportCommand command(Report report) {
            return new ReportCommand("demo", ID, 2, report);
        }

        /** Runs the report and returns the change ReportJob handed the store. */
        @SuppressWarnings("unchecked")
        private UnaryOperator<Job> changeFor(Report report) {
            ArgumentCaptor<UnaryOperator<Job>> change = ArgumentCaptor.forClass(UnaryOperator.class);
            when(store.record(eq(ID), eq("demo"), eq(2L), eq(NOW), change.capture()))
                    .thenReturn(Result.ok(new Refused("not under test")));

            reportJob().report(command(report));

            return change.getValue();
        }

        // The lease is checked against the queue's clock, like claim and heartbeat.
        @Test
        void asksTheStoreWithTheWorkersLeaseAndTheQueuesClock() {
            when(store.record(eq(ID), eq("demo"), eq(2L), eq(NOW), any())).thenReturn(Result.ok(new Refused("x")));

            reportJob().report(command(new Release()));

            verify(store).record(eq(ID), eq("demo"), eq(2L), eq(NOW), any());
        }

        @Test
        void succeededChangesTheJobToSucceededWithTheResult() {
            Job after = changeFor(new Succeeded("{\"hash\":\"ab12\"}")).apply(leased(2));

            assertThat(after.status()).isEqualTo(JobStatus.SUCCEEDED);
            assertThat(after.result()).contains("{\"hash\":\"ab12\"}");
        }

        @Test
        void permanentChangesTheJobToFailedWithTheReason() {
            Job after = changeFor(new Permanent("bad input")).apply(leased(2));

            assertThat(after.status()).isEqualTo(JobStatus.FAILED);
            assertThat(after.lastError()).contains("bad input");
        }

        // The wait depends on the job's attempts, which only the stored job knows: attempt 2
        // with no jitter waits 10 s.
        @Test
        void tryAgainWaitsTheBackoffForTheJobsAttempt() {
            Job after = changeFor(new TryAgain("handler returned 503")).apply(leased(2));

            assertThat(after.status()).isEqualTo(JobStatus.RETRY_WAIT);
            assertThat(after.retryAt()).contains(NOW.plusSeconds(10));
            assertThat(after.lastError()).contains("handler returned 503");
        }

        @Test
        void releaseGivesTheAttemptBack() {
            Job after = changeFor(new Release()).apply(leased(2));

            assertThat(after.status()).isEqualTo(JobStatus.QUEUED);
            assertThat(after.attempts()).isEqualTo(1);
        }

        @Test
        void recordedReturnsTheNewStatus() {
            Job succeeded = leased(2).succeeded("{}");
            when(store.record(eq(ID), eq("demo"), eq(2L), eq(NOW), any())).thenReturn(Result.ok(new Recorded(succeeded)));

            assertThat(reportJob().report(command(new Succeeded("{}")))).isEqualTo(Result.ok(JobStatus.SUCCEEDED));
        }

        @Test
        void refusedIsLeaseLostWithTheReason() {
            when(store.record(eq(ID), eq("demo"), eq(2L), eq(NOW), any()))
                    .thenReturn(Result.ok(new Refused("lease expired at " + EXPIRY)));

            assertThat(reportJob().report(command(new Succeeded("{}"))))
                    .isEqualTo(Result.err(new LeaseLost("lease expired at " + EXPIRY)));
        }

        @Test
        void storeFailureIsStoreUnavailable() {
            when(store.record(eq(ID), eq("demo"), eq(2L), eq(NOW), any()))
                    .thenReturn(Result.err(new Unavailable("disk read failed")));

            assertThat(reportJob().report(command(new Succeeded("{}"))))
                    .isEqualTo(Result.err(new StoreUnavailable("disk read failed")));
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    class Store {

        private final InMemoryJobStore store = new InMemoryJobStore(0, 1);

        @Test
        void aValidReportIsAppliedAndStored() {
            Job job = submitAndClaim();

            Recording recording = record(job.id(), "demo", 1, NOW.plusSeconds(5), j -> j.succeeded("{}"));

            assertThat(recording).isInstanceOf(Recorded.class);
            assertThat(((Recorded) recording).job().status()).isEqualTo(JobStatus.SUCCEEDED);
            assertThat(stored(job.id()).status()).isEqualTo(JobStatus.SUCCEEDED);
        }

        @Test
        void anUnknownJobIsRefused() {
            assertThat(record(new JobId("s0-g1-999"), "demo", 1, NOW, j -> j.succeeded("{}")))
                    .isEqualTo(new Refused("no such job"));
        }

        // Same answer as unknown: a worker can't finish another customer's job, or learn it exists.
        @Test
        void anotherAccountsJobIsRefusedAsUnknown() {
            Job job = submitAndClaim();

            assertThat(record(job.id(), "acme", 1, NOW, j -> j.succeeded("{}"))).isEqualTo(new Refused("no such job"));
            assertThat(stored(job.id()).status()).isEqualTo(JobStatus.LEASED);
        }

        // Expired means expired, even if the reaper hasn't taken the job back yet.
        @Test
        void aReportAfterTheLeaseExpiredIsRefusedAndChangesNothing() {
            Job job = submitAndClaim();

            assertThat(record(job.id(), "demo", 1, EXPIRY.plusSeconds(1), j -> j.succeeded("{}")))
                    .isEqualTo(new Refused("lease expired at " + EXPIRY));
            assertThat(stored(job.id())).isEqualTo(job);
        }

        @Test
        void aReportOnAnOldLeaseIsRefused() {
            Job job = submitAndClaim();

            assertThat(record(job.id(), "demo", 7, NOW, j -> j.succeeded("{}")))
                    .isEqualTo(new Refused("lease 7 is not the current lease (1)"));
        }

        // A repeated report (the worker retried after a network blip) can't change a finished job.
        @Test
        void aSecondReportOnAFinishedJobIsRefused() {
            Job job = submitAndClaim();
            record(job.id(), "demo", 1, NOW.plusSeconds(5), j -> j.succeeded("{\"first\":1}"));

            assertThat(record(job.id(), "demo", 1, NOW.plusSeconds(6), j -> j.failed("late")))
                    .isEqualTo(new Refused("job is SUCCEEDED, not leased"));
            assertThat(stored(job.id()).result()).contains("{\"first\":1}");
        }

        // Jobs that waited patiently aren't pushed back by one that was handed out and returned.
        @Test
        void aReleasedJobGoesToTheBackOfTheLine() {
            Job released = submitAndClaim();
            Job waiting = submit();

            record(released.id(), "demo", 1, NOW.plusSeconds(5), Job::released);

            assertThat(claim().orElseThrow().id()).isEqualTo(waiting.id());
            Job again = claim().orElseThrow();
            assertThat(again.id()).isEqualTo(released.id());
            assertThat(again.attempts()).isEqualTo(1);     // the released attempt didn't count
        }

        // It's out of the line until the sweep puts it back, so no worker can claim it early.
        @Test
        void aJobWaitingToRetryCannotBeClaimed() {
            Job job = submitAndClaim();

            record(job.id(), "demo", 1, NOW.plusSeconds(5), j -> j.retryLater("503", NOW.plusSeconds(15)));

            assertThat(claim()).isEmpty();
        }

        private Job submit() {
            Job job = Job.queued(store.nextId(), "demo", Optional.empty(), "hash", "hash", "{}", 3, NOW);
            store.insert(job);
            return job;
        }

        private Job submitAndClaim() {
            submit();
            return claim().orElseThrow();
        }

        private Optional<Job> claim() {
            return switch (store.claimNext("demo", "hash", EXPIRY)) {
                case Ok(Optional<Job> job) -> job;
                case Err(StoreError error) -> throw new AssertionError("in-memory store failed: " + error);
            };
        }

        private Recording record(JobId id, String account, long lease, Instant now, UnaryOperator<Job> change) {
            return switch (store.record(id, account, lease, now, change)) {
                case Ok(Recording recording) -> recording;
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
        private final ReportJob reportJob = new ReportJob(store, clock, new Backoff(() -> 0.0));
        private final ReapLeases sweep = new ReapLeases(store, clock);

        @Test
        void aSuccessfulRunEndsSucceededWithItsResult() {
            Job job = submitAndClaim(3);

            clock.set(NOW.plusSeconds(2));
            assertThat(report(job, new Succeeded("{\"hash\":\"ab12\"}"))).isEqualTo(Result.ok(JobStatus.SUCCEEDED));

            assertThat(stored(job.id()).result()).contains("{\"hash\":\"ab12\"}");
            assertThat(claim()).isEmpty();
        }

        // Try again at 1 s → waits 5 s (attempt 1, no jitter) → the sweep at 6 s puts it back
        // → a worker claims it as attempt 2.
        @Test
        void aTemporaryFailureRunsAgainAfterItsWait() {
            Job job = submitAndClaim(3);

            clock.set(NOW.plusSeconds(1));
            assertThat(report(job, new TryAgain("handler returned 503"))).isEqualTo(Result.ok(JobStatus.RETRY_WAIT));

            clock.set(NOW.plusSeconds(5));
            assertThat(sweep.reap()).isEqualTo(Result.ok(new Reaped(0, 0, 0)));     // due at 6 s, not yet
            assertThat(claim()).isEmpty();

            clock.set(NOW.plusSeconds(6));
            assertThat(sweep.reap()).isEqualTo(Result.ok(new Reaped(0, 0, 1)));

            Job again = claim().orElseThrow();
            assertThat(again.id()).isEqualTo(job.id());
            assertThat(again.attempts()).isEqualTo(2);
            assertThat(again.leaseNumber()).isEqualTo(2);
        }

        // Three attempts, three 503s: the third report fails it, with the last reason kept.
        @Test
        void aJobThatKeepsFailingTemporarilyFailsAfterItsLastAttempt() {
            JobId id = store.nextId();
            store.insert(Job.queued(id, "demo", Optional.empty(), "hash", "hash", "{}", 3, NOW));

            for (int attempt = 1; attempt <= 3; attempt++) {
                Job job = claim().orElseThrow();
                report(job, new TryAgain("handler returned 503 (try " + attempt + ")"));
                clock.set(clock.instant().plusSeconds(60));     // past any wait
                sweep.reap();
            }

            Job failed = stored(id);
            assertThat(failed.status()).isEqualTo(JobStatus.FAILED);
            assertThat(failed.lastError()).contains("handler returned 503 (try 3)");
            assertThat(claim()).isEmpty();
        }

        // The network dropped the heartbeats; the handler finished after the lease ended. The
        // result is turned away and the job runs again: the handler's idempotency makes that safe.
        @Test
        void aSuccessAfterTheLeaseExpiredIsRefusedAndTheJobRunsAgain() {
            Job job = submitAndClaim(3);

            clock.set(NOW.plusSeconds(31));
            assertThat(report(job, new Succeeded("{}")))
                    .isEqualTo(Result.err(new LeaseLost("lease expired at " + EXPIRY)));

            assertThat(sweep.reap()).isEqualTo(Result.ok(new Reaped(1, 0, 0)));
            assertThat(claim().orElseThrow().leaseNumber()).isEqualTo(2);
        }

        private void submit(int maxAttempts) {
            store.insert(Job.queued(store.nextId(), "demo", Optional.empty(), "hash", "hash", "{}", maxAttempts, NOW));
        }

        private Job submitAndClaim(int maxAttempts) {
            submit(maxAttempts);
            return claim().orElseThrow();
        }

        private Optional<Job> claim() {
            return switch (claimJob.claim(new ClaimJobQuery("demo", "hash"))) {
                case Ok(Optional<Job> job) -> job;
                case Err(var error) -> throw new AssertionError("claim failed: " + error);
            };
        }

        private Result<JobStatus, ReportError> report(Job job, Report report) {
            return reportJob.report(new ReportCommand("demo", job.id(), job.leaseNumber(), report));
        }

        private Job stored(JobId id) {
            return switch (store.get(id)) {
                case Ok(Optional<Job> job) -> job.orElseThrow();
                case Err(StoreError error) -> throw new AssertionError("in-memory store failed: " + error);
            };
        }
    }
}
