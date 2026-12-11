package dev.oseer.execution;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Remembers whether a vault entry is usable, never its value.
 *
 * A Windows read is a PowerShell child that compiles the Credential Manager helper, and every
 * dashboard page asked for the status of every connection on load. Dispatch still reads the
 * value each time ({@link #read}); only {@link #presence} is cached, for {@link #TTL}, and a
 * write or delete through this store forgets the entry.
 */
public final class PresenceCachingStore implements OsCredentialStore {
    public static final Duration TTL = Duration.ofMinutes(2);

    private final OsCredentialStore delegate;
    private final LongSupplier clock;
    private final Map<String, Entry> answers = new ConcurrentHashMap<>();
    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    private record Entry(Presence presence, long at) {}

    public PresenceCachingStore(OsCredentialStore delegate) { this(delegate, System::nanoTime); }

    public PresenceCachingStore(OsCredentialStore delegate, LongSupplier clock) {
        this.delegate = delegate;
        this.clock = clock;
    }

    @Override public boolean available() { return delegate.available(); }

    @Override public String read(String target) { return delegate.read(target); }

    @Override public void write(String target, String secret) {
        synchronized (lockFor(target)) {
            answers.remove(target);
            delegate.write(target, secret);
            answers.remove(target);
        }
    }

    @Override public void delete(String target) {
        synchronized (lockFor(target)) {
            answers.remove(target);
            delegate.delete(target);
            answers.remove(target);
        }
    }

    @Override public Presence presence(String target) {
        long now = clock.getAsLong();
        Entry cached = answers.get(target);
        if (cached != null && now - cached.at() < TTL.toNanos()) return cached.presence();
        synchronized (lockFor(target)) {
            now = clock.getAsLong();
            cached = answers.get(target);
            if (cached != null && now - cached.at() < TTL.toNanos()) return cached.presence();
            Presence answer = delegate.presence(target);
            answers.put(target, new Entry(answer, clock.getAsLong()));
            return answer;
        }
    }

    private Object lockFor(String target) {
        return locks.computeIfAbsent(target, ignored -> new Object());
    }
}
