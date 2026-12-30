package dev.conveyor.internal.job.domain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.EnumSet;
import java.util.Set;
import java.util.stream.Stream;

import static dev.conveyor.internal.job.domain.JobStatus.FAILED;
import static dev.conveyor.internal.job.domain.JobStatus.LEASED;
import static dev.conveyor.internal.job.domain.JobStatus.QUEUED;
import static dev.conveyor.internal.job.domain.JobStatus.RETRY_WAIT;
import static dev.conveyor.internal.job.domain.JobStatus.SUCCEEDED;
import static org.assertj.core.api.Assertions.assertThat;

/** The lifecycle: which status moves are allowed. Matches the diagram in CONVEYOR.md. */
class JobStatusTest {

    record Move(JobStatus from, JobStatus to) {
        @Override
        public String toString() {
            return from + " -> " + to;
        }
    }

    /** The only arrows in the lifecycle. Everything not listed here must be refused. */
    private static final Set<Move> ALLOWED = Set.of(
            new Move(QUEUED, LEASED),        // a worker claims it
            new Move(LEASED, SUCCEEDED),     // the handler succeeded
            new Move(LEASED, RETRY_WAIT),    // "try again" error, attempts left
            new Move(LEASED, FAILED),        // "permanent" error, or the last attempt failed
            new Move(LEASED, QUEUED),        // lease expired, or the runner released it
            new Move(RETRY_WAIT, QUEUED),    // backoff passed
            new Move(FAILED, QUEUED));       // the customer re-runs it

    static Stream<Move> allowedMoves() {
        return ALLOWED.stream();
    }

    // Built from every pair of statuses rather than written by hand, so no pair is
    // forgotten, including any status added later.
    static Stream<Move> refusedMoves() {
        return Arrays.stream(JobStatus.values())
                .flatMap(from -> Arrays.stream(JobStatus.values()).map(to -> new Move(from, to)))
                .filter(move -> !ALLOWED.contains(move));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("allowedMoves")
    void allowsEveryArrowInTheLifecycle(Move move) {
        assertThat(move.from().canMoveTo(move.to())).isTrue();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refusedMoves")
    void refusesEveryOtherMove(Move move) {
        assertThat(move.from().canMoveTo(move.to())).isFalse();
    }

    // Guards the test itself: 5 statuses make 25 pairs, 7 allowed, so 18 must be refused.
    @Test
    void everyPairIsCovered() {
        assertThat(refusedMoves().count()).isEqualTo(18);
    }

    // A finished job stays finished. Re-run applies to FAILED only (decision 13).
    @Test
    void succeededIsFinal() {
        for (JobStatus next : JobStatus.values()) {
            assertThat(SUCCEEDED.canMoveTo(next)).as("SUCCEEDED -> %s", next).isFalse();
        }
    }

    // A status no job can ever reach would be dead code, or a missing arrow.
    @Test
    void everyStatusCanBeReachedFromQueued() {
        Set<JobStatus> reached = EnumSet.of(QUEUED);
        Deque<JobStatus> toVisit = new ArrayDeque<>(reached);
        while (!toVisit.isEmpty()) {
            JobStatus current = toVisit.pop();
            for (JobStatus next : JobStatus.values()) {
                if (current.canMoveTo(next) && reached.add(next)) {
                    toVisit.push(next);
                }
            }
        }

        assertThat(reached).containsExactlyInAnyOrder(JobStatus.values());
    }
}
