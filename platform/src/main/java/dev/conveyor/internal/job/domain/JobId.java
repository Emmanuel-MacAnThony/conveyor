package dev.conveyor.internal.job.domain;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * A job's id, e.g. {@code s0-g1-42}: shard 0, generation 1, job 42.
 *
 * <p>The shard is in the id so {@code GET /jobs/{id}} goes straight to the one shard that
 * holds the job. The generation is in it so a shard rebuilt on an empty disk can tell a job
 * it lost (older generation → 410 Gone) from one that never existed (404). Decision 24.
 */
public record JobId(String value) {

    // Exactly the shape of() produces: lower-case s and g, digits only (so no minus signs),
    // nothing before or after. Anything else can't be an id we handed out.
    private static final Pattern SHAPE = Pattern.compile("s\\d+-g\\d+-\\d+");

    public static JobId of(int shard, long generation, long sequence) {
        return new JobId("s" + shard + "-g" + generation + "-" + sequence);
    }

    /**
     * The id in {@code text}, or empty if it isn't shaped like {@code s0-g1-42}. Used on ids
     * that come from outside (a URL), so a malformed one is a 400 instead of a store lookup.
     */
    public static Optional<JobId> parse(String text) {
        // matches() needs the whole string to fit, so "s0-g1-7 " (trailing space) fails.
        if (text == null || !SHAPE.matcher(text).matches()) {
            return Optional.empty();
        }
        return Optional.of(new JobId(text));
    }

    @Override
    public String toString() {
        return value;
    }
}
