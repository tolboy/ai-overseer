package dev.oseer.dashboard;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.function.LongSupplier;

/**
 * One cached dashboard snapshot, shared by every open page and the event stream.
 *
 * Rebuilt when the watcher's version moves, when it is older than {@link #LIVE_MAX_AGE}
 * (relative times such as "running for" stay fresh), or, without a live watcher, older than
 * {@link #BLIND_MAX_AGE}, which is the old poll interval.
 */
final class SnapshotCache<T> {
    static final Duration LIVE_MAX_AGE = Duration.ofSeconds(15);
    static final Duration BLIND_MAX_AGE = Duration.ofSeconds(2);

    private final LongSupplier version;
    private final java.util.function.BooleanSupplier live;
    private final LongSupplier clock;
    private T value;
    private long builtVersion = Long.MIN_VALUE;
    private long builtAt;
    private int builds;

    SnapshotCache(LongSupplier version, java.util.function.BooleanSupplier live, LongSupplier clock) {
        this.version = version;
        this.live = live;
        this.clock = clock;
    }

    synchronized T get(Callable<T> build) throws Exception {
        long now = clock.getAsLong();
        long current = version.getAsLong();
        long maxAge = (live.getAsBoolean() ? LIVE_MAX_AGE : BLIND_MAX_AGE).toNanos();
        if (value == null || current != builtVersion || now - builtAt >= maxAge) {
            // Read the version first: a change during the build moves it again and rebuilds next time.
            value = build.call();
            builtVersion = current;
            builtAt = now;
            builds++;
        }
        return value;
    }

    synchronized void invalidate() { value = null; }

    synchronized int builds() { return builds; }
}
