package dev.conveyor.agent.pkg;

/**
 * Either a value (Ok) or a predictable failure (Err). The same small type as platform's;
 * copied rather than shared because the agent must never depend on platform.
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
