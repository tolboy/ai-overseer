package dev.oseer.role;

import dev.oseer.config.Connection;
import dev.oseer.config.ConnectionStore;
import dev.oseer.config.Profile;
import dev.oseer.config.UserConfig;
import dev.oseer.core.OseerLog;
import dev.oseer.core.Platform;
import dev.oseer.core.Preconditions;
import dev.oseer.execution.CredentialResolver;
import dev.oseer.process.ProcessRunner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Probes executable and credential availability for role profiles, and collects registered
 * connection environment variable names that must be stripped from child vendor processes.
 */
final class ExecutableProbe {

    private static final OseerLog LOG = OseerLog.of(ExecutableProbe.class);
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(10);

    private ExecutableProbe() {}

    static boolean isAvailable(ProcessRunner processes, Profile profile) {
        if (profile == null) return false;
        if ("api".equals(profile.runner())) {
            return hasReadyConnection(profile);
        }
        if ("local".equals(profile.runner())) {
            return true;
        }
        if (profile.harness() != null) {
            if (profile.harnessExecutable() == null || !Files.isExecutable(profile.harnessExecutable())) {
                return false;
            }
            return hasReadyConnection(profile);
        }
        if (profile.command() == null) return false;
        String command = "orca".equals(profile.runner()) ? "orca" : profile.command();
        if (command.contains("/") || command.contains("\\")) {
            return Files.isExecutable(Path.of(command));
        }
        // A bare name with whitespace or control characters cannot be found on PATH anyway,
        // and the name is never spliced into shell text: `oseer doctor` probes every loaded
        // profile, including ones nobody has verified, so a command such as `x; rm -rf ~`
        // must stay an argument (major 10).
        if (command.isBlank() || command.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))) {
            return false;
        }
        List<String> probe = Platform.isWindows()
                ? List.of("where.exe", command)
                : List.of("sh", "-c", "command -v -- \"$1\"", "sh", command);
        try {
            ProcessRunner.Result result = Preconditions.requireNonNull(processes, "processes")
                    .run(probe, Path.of("."), PROBE_TIMEOUT);
            return result.ok() && !result.stdout().isBlank();
        } catch (Exception failure) {
            Preconditions.restoreInterrupt(failure);
            LOG.debug("Executable availability probe failed for command " + command, failure);
            return false;
        }
    }

    private static boolean hasReadyConnection(Profile profile) {
        if (profile.apiConnection() == null || !profile.apiConnection().enabled()) return false;
        String state = String.valueOf(new CredentialResolver()
                .status(profile.apiConnection()).get("state"));
        return "ready".equals(state) || "not_required".equals(state);
    }

    /**
     * Collects every connection API-key environment variable from the current user config snapshot
     * plus live disk registrations so long-running loops never leak newly added credentials.
     */
    static Set<String> registeredConnectionVariables(UserConfig user) throws IOException {
        Objects.requireNonNull(user, "user");
        Set<String> variables = user.connections().values().stream()
                .map(Connection::apiKeyEnv)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (user.home() != null) {
            // A failed read cannot establish which credential names the child must lose.
            variables.addAll(new ConnectionStore(user.home()).registeredApiKeyEnvVariables());
        }
        return variables;
    }
}
