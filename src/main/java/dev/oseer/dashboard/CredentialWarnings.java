package dev.oseer.dashboard;

import dev.oseer.config.Connection;
import dev.oseer.config.Profile;
import dev.oseer.config.UserConfig;
import dev.oseer.execution.CredentialAudit;
import dev.oseer.execution.CredentialResolver;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * The credential warnings {@code /api/state} carries, computed once and reused.
 *
 * The page polls {@code /api/state} every two seconds. Checking an OS-store reference reads the
 * vault, and on Windows every read is a PowerShell child that compiles its Credential Manager
 * helper: one process tree per OS-store connection per poll kept a laptop busy for as long as
 * the page was open. The answer only changes when the connections or the lineup change (the
 * fingerprint), when the dashboard itself edits a connection ({@link #invalidate()}), or after
 * {@link #TTL} for a change made outside it.
 */
final class CredentialWarnings {
    static final Duration TTL = Duration.ofMinutes(2);

    private final CredentialResolver resolver;
    private final LongSupplier clock;
    private String fingerprint;
    private long computedAt;
    private List<Map<String, Object>> cached;

    CredentialWarnings(CredentialResolver resolver) {
        this(resolver, System::nanoTime);
    }

    CredentialWarnings(CredentialResolver resolver, LongSupplier clock) {
        this.resolver = Objects.requireNonNull(resolver, "resolver");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    synchronized List<Map<String, Object>> get(UserConfig user) {
        String key = fingerprint(user);
        long now = clock.getAsLong();
        if (cached != null && key.equals(fingerprint) && now - computedAt < TTL.toNanos()) return cached;
        cached = List.copyOf(CredentialAudit.unresolved(user, resolver));
        fingerprint = key;
        computedAt = now;
        return cached;
    }

    synchronized void invalidate() {
        cached = null;
    }

    /** Which connections a role can reach and how each is referenced; never a credential value. */
    static String fingerprint(UserConfig user) {
        StringBuilder key = new StringBuilder();
        if (user.policy() != null) {
            user.policy().roles().forEach((role, spec) -> {
                for (String name : spec.profiles()) {
                    Profile profile = user.profiles().get(name);
                    key.append(role).append('=').append(name).append(':')
                            .append(profile == null ? "" : profile.connectionRef()).append(';');
                }
            });
        }
        for (Connection connection : user.connections().values()) {
            key.append('|').append(connection.id()).append(':').append(connection.enabled())
                    .append(':').append(connection.credentialRef());
        }
        return key.toString();
    }
}
