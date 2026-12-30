package dev.conveyor.internal.job.domain;

/**
 * A job's id, e.g. {@code s0-g1-42}: shard 0, generation 1, job 42.
 *
 * <p>The shard is in the id so {@code GET /jobs/{id}} goes straight to the one shard that
 * holds the job. The generation is in it so a shard rebuilt on an empty disk can tell a job
 * it lost (older generation → 410 Gone) from one that never existed (404). Decision 24.
 */
public record JobId(String value) {

    public static JobId of(int shard, long generation, long sequence) {
        return new JobId("s" + shard + "-g" + generation + "-" + sequence);
    }

    @Override
    public String toString() {
        return value;
    }
}
