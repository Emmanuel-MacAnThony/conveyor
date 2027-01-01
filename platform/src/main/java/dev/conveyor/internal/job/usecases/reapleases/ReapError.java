package dev.conveyor.internal.job.usecases.reapleases;

/** Every way a sweep can fail. Nothing is lost: the next sweep, 10 s later, tries again. */
public sealed interface ReapError {

    record StoreUnavailable(String reason) implements ReapError {}
}
