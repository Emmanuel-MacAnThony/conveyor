package dev.conveyor.pkg;

/**
 * Either it worked ({@link Ok}, holding the value) or it failed ({@link Err}, holding the
 * error). Never both, never neither.
 *
 * <p>Failures we can predict (bad input, a reused key, the store being down) come back as
 * an Err instead of being thrown. A switch over a Result must handle both sides, so the
 * compiler stops a caller from forgetting the failure case. Only real bugs stay exceptions.
 */
public sealed interface Result<T, E> {

    record Ok<T, E>(T value) implements Result<T, E> {}

    record Err<T, E>(E error) implements Result<T, E> {}

    static <T, E> Result<T, E> ok(T value) {
        return new Ok<>(value);
    }

    static <T, E> Result<T, E> err(E error) {
        return new Err<>(error);
    }
}
