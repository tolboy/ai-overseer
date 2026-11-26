package dev.oseer.core;

import java.util.Objects;

/**
 * Fail-fast null safety, invariant validation, and fatal-error helpers.
 */
public final class Preconditions {

    private Preconditions() {}

    public static <T> T requireNonNull(T value, String name) {
        return Objects.requireNonNull(value, name + " must not be null");
    }

    public static String requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    public static long requirePositive(long value, String name) {
        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be positive, got " + value);
        }
        return value;
    }

    public static long requireNonNegative(long value, String name) {
        if (value < 0) {
            throw new IllegalArgumentException(name + " must not be negative, got " + value);
        }
        return value;
    }

    /**
     * Never swallow fatal JVM errors (such as {@link OutOfMemoryError} or
     * {@link StackOverflowError}) even inside best-effort boundary guards.
     */
    public static void rethrowIfFatal(Error error) {
        if (error instanceof VirtualMachineError vmError) {
            throw vmError;
        }
    }

    /** Restores the current thread's interrupt status when catching {@link InterruptedException}. */
    public static void restoreInterrupt(Throwable failure) {
        if (failure instanceof InterruptedException) {
            Thread.currentThread().interrupt();
        }
    }
}
