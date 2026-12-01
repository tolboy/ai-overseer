package dev.oseer.cli;

import dev.oseer.config.ConnectionStore;
import dev.oseer.config.Profile;
import dev.oseer.config.ProfileVerifier;
import dev.oseer.config.UserConfig;
import dev.oseer.core.OseerLog;
import dev.oseer.execution.DirectCliExecutor;
import dev.oseer.process.ProcessRunner;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code oseer doctor --live}: ask each configured vendor CLI whether it actually starts (#39).
 *
 * <p>{@code verified_on} says a probe passed on a date. It does not say the CLI still starts
 * today: a vendor update, a moved binary or a PATH that differs between a shell and the
 * dashboard all break a profile while its stamp stays green, and the run finds out at
 * dispatch, after the baseline has been paid for.</p>
 *
 * <p>Two depths. The default runs {@code <command> --version}: no model call, no prompt, no
 * spend, one answer per distinct command. {@code --probe} runs the profile's own
 * {@code verification.probe} (a real, minimal model call through the CLI on its own
 * subscription) and never stamps; its transcript goes to {@code verification/live/}, so the
 * transcript a stamp was based on is not replaced.</p>
 *
 * <p>What is never run: an {@code api} profile (a probe there spends API credit, and some
 * vendors may only be used through their CLI), a harness profile, a local HTTP runner, and
 * Orca. They are listed as {@code skipped} with the reason. The argv is fixed — the command
 * and {@code --version} — so no login or logout flow can be reached; registered credential
 * variables are removed from the child's environment at both depths (nothing is started when
 * they cannot be listed), and output is redacted and clipped.</p>
 */
final class DoctorLive {
    static final Duration VERSION_TIMEOUT = Duration.ofSeconds(15);
    static final Duration PROBE_TIMEOUT = Duration.ofMinutes(3);
    private static final int CLIP = 200;

    /** Runs one depth's probe for one profile; separate so tests need no vendor binary. */
    interface Prober {
        ProcessRunner.Result version(List<String> argv, Path directory, Duration timeout) throws Exception;

        ProfileVerifier.Probe probe(Profile profile, Path home, Duration timeout, Path transcripts) throws Exception;
    }

    record Options(boolean live, boolean probe, Duration timeout, Set<String> only) {
        static Options parse(String[] args) {
            Set<String> only = new LinkedHashSet<>();
            for (int index = 0; index < args.length; index++) {
                if (!"--profile".equals(args[index]) && !"--live-timeout".equals(args[index])) continue;
                if (index + 1 >= args.length || args[index + 1].startsWith("--")) {
                    throw new IllegalArgumentException(args[index] + " needs a value");
                }
                if ("--profile".equals(args[index])) only.add(args[index + 1]);
                index++;
            }
            boolean probe = CliOptions.hasFlag(args, "--probe");
            boolean live = CliOptions.hasFlag(args, "--live") || probe;
            Duration timeout = probe ? PROBE_TIMEOUT : VERSION_TIMEOUT;
            String raw = CliOptions.option(args, "--live-timeout", null);
            if (raw != null) {
                long seconds;
                try {
                    seconds = Long.parseLong(raw);
                } catch (NumberFormatException notANumber) {
                    throw new IllegalArgumentException("--live-timeout must be 1..600 seconds");
                }
                if (seconds < 1 || seconds > 600) {
                    throw new IllegalArgumentException("--live-timeout must be 1..600 seconds");
                }
                timeout = Duration.ofSeconds(seconds);
            }
            return new Options(live, probe, timeout, only);
        }
    }

    private DoctorLive() {}

    static Prober defaultProber(ProcessRunner processes, Set<String> strippedVariables) {
        // Both depths launch through the stripped runner: earlier explicit overrides of a
        // credential variable are dropped too, not only the inherited value.
        ProcessRunner child = processes.withoutEnvironmentAndOverrides(strippedVariables);
        return new Prober() {
            @Override
            public ProcessRunner.Result version(List<String> argv, Path directory, Duration timeout) throws Exception {
                List<String> resolved = new ArrayList<>(argv);
                // Windows does not find an npm .cmd shim by its bare name; runs resolve it the
                // same way, so doctor must not call a working CLI broken.
                resolved.set(0, DirectCliExecutor.resolveExecutable(argv.get(0), directory));
                return child.run(resolved, directory, timeout, 16 * 1024);
            }

            @Override
            public ProfileVerifier.Probe probe(Profile profile, Path home, Duration timeout, Path transcripts)
                    throws Exception {
                return new ProfileVerifier(child).run(profile, home, timeout, home, transcripts);
            }
        };
    }

    /**
     * Launches nothing. Used when the credential variables cannot be listed: a child that
     * might inherit an unlisted key is not started (fails closed).
     */
    static Prober refusingProber(String reason) {
        return new Prober() {
            @Override
            public ProcessRunner.Result version(List<String> argv, Path directory, Duration timeout) {
                throw new IllegalStateException(reason);
            }

            @Override
            public ProfileVerifier.Probe probe(Profile profile, Path home, Duration timeout, Path transcripts) {
                throw new IllegalStateException(reason);
            }
        };
    }

    /** The prober doctor uses: the default one, or a refusing one when credentials can't be listed. */
    static Prober proberFor(UserConfig user, ProcessRunner processes) {
        try {
            return defaultProber(processes, credentialVariables(user));
        } catch (IOException unreadable) {
            return refusingProber("cannot list registered credential variables (a connection file under "
                    + "connections/ is unreadable), so no CLI was started; fix it and run doctor again");
        }
    }

    /** Registered credential variables, which a probe's child process must not inherit. */
    static Set<String> credentialVariables(UserConfig user) throws IOException {
        Set<String> names = new LinkedHashSet<>();
        user.connections().values().forEach(connection -> {
            if (connection.apiKeyEnv() != null) names.add(connection.apiKeyEnv());
        });
        names.addAll(new ConnectionStore(user.home()).registeredApiKeyEnvVariables());
        return names;
    }

    static Map<String, Object> run(UserConfig user, Options options, Prober prober) {
        for (String name : options.only()) {
            if (!user.profiles().containsKey(name)) {
                throw new IllegalArgumentException("doctor --profile: no profile named '" + name + "'");
            }
        }
        Set<String> roster = rosterProfiles(user);
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, Map<String, Object>> byCommand = new HashMap<>();
        for (Profile profile : user.profiles().values()) {
            if (!options.only().isEmpty() && !options.only().contains(profile.name())) continue;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("profile", profile.name());
            row.put("vendor", profile.vendor());
            row.put("in_roster", roster.contains(profile.name()));
            String skip = skipReason(profile);
            if (skip != null) {
                row.put("status", "skipped");
                row.put("reason", skip);
                rows.add(row);
                continue;
            }
            row.put("command", profile.command());
            boolean declared = profile.verificationProbe() != null && !profile.verificationProbe().isBlank();
            if (options.probe() && declared) {
                row.put("depth", "probe");
                probe(row, profile, user.home(), options.timeout(), prober);
            } else {
                row.put("depth", "version");
                if (options.probe()) row.put("note", "no verification.probe declared; asked for --version instead");
                Map<String, Object> earlier = byCommand.get(profile.command());
                if (earlier != null) {
                    for (String key : List.of("status", "exit_code", "timed_out", "duration_ms", "output", "error")) {
                        if (earlier.containsKey(key)) row.put(key, earlier.get(key));
                    }
                    row.put("shared_with", earlier.get("profile"));
                } else {
                    version(row, profile, user.home(), options.timeout(), prober);
                    byCommand.put(profile.command(), row);
                }
            }
            rows.add(row);
        }
        long ok = rows.stream().filter(row -> "ok".equals(row.get("status"))).count();
        List<String> failed = rows.stream().filter(row -> "failed".equals(row.get("status")))
                .map(row -> String.valueOf(row.get("profile"))).toList();
        List<String> rosterFailed = rows.stream()
                .filter(row -> "failed".equals(row.get("status")) && Boolean.TRUE.equals(row.get("in_roster")))
                .map(row -> String.valueOf(row.get("profile"))).toList();
        Map<String, Object> report = new LinkedHashMap<>();
        // Only a profile the policy can dispatch decides the verdict: a broken CLI nobody
        // routes to is worth listing, not worth failing doctor over.
        report.put("ok", rosterFailed.isEmpty());
        report.put("depth", options.probe() ? "probe" : "version");
        report.put("timeout_seconds", options.timeout().toSeconds());
        report.put("probed", ok + failed.size());
        report.put("passed", ok);
        report.put("failed", failed);
        report.put("failed_in_roster", rosterFailed);
        report.put("stamps_changed", false);
        report.put("profiles", rows);
        return report;
    }

    private static String skipReason(Profile profile) {
        if ("api".equals(profile.runner())) {
            return "api runner: a live call spends API credit; use `oseer profiles --verify " + profile.name() + "`";
        }
        if (profile.harness() != null) return "harness profile: proven by its own verification, not a CLI call";
        if ("local".equals(profile.runner())) return "local HTTP runner: no vendor CLI to ask";
        if ("orca".equals(profile.runner())) return "orca runner: see `oseer check`";
        String command = profile.command();
        if (command == null || command.isBlank()) return "no command";
        if (command.chars().anyMatch(Character::isISOControl)) return "command contains control characters; not run";
        boolean path = command.contains("/") || command.contains("\\");
        if (!path && command.chars().anyMatch(Character::isWhitespace)) {
            // A bare name with a space is not an executable name (see ExecutableProbe). A pinned
            // path may contain spaces (C:\Program Files\...): it is one argv element, never a shell.
            return "command contains whitespace; not run";
        }
        return null;
    }

    private static void version(Map<String, Object> row, Profile profile, Path home, Duration timeout, Prober prober) {
        try {
            ProcessRunner.Result result = prober.version(List.of(profile.command(), "--version"), home, timeout);
            row.put("status", result.ok() ? "ok" : "failed");
            row.put("exit_code", (long) result.exitCode());
            row.put("timed_out", result.timedOut());
            row.put("duration_ms", result.durationMillis());
            String output = firstLine(result.stdout());
            if (output.isEmpty()) output = firstLine(result.stderr());
            row.put("output", output);
            if (!result.ok()) {
                row.put("error", result.timedOut() ? "no answer within " + timeout.toSeconds() + "s"
                        : firstLine(result.stderr()).isEmpty() ? "exit " + result.exitCode() : firstLine(result.stderr()));
            }
        } catch (Exception failure) {
            row.put("status", "failed");
            row.put("error", clip(OseerLog.redact(failure.getClass().getSimpleName() + ": " + failure.getMessage())));
        }
    }

    private static void probe(Map<String, Object> row, Profile profile, Path home, Duration timeout, Prober prober) {
        try {
            ProfileVerifier.Probe probe = prober.probe(profile, home, timeout, home.resolve("verification").resolve("live"));
            row.put("status", probe.ok() ? "ok" : "failed");
            row.put("exit_code", (long) probe.exitCode());
            row.put("timed_out", probe.timedOut());
            if (probe.expected() != null) row.put("answer_found", probe.answerFound());
            row.put("output", firstLine(probe.stdoutTail()));
            if (!probe.ok()) {
                row.put("error", probe.timedOut() ? "no answer within " + timeout.toSeconds() + "s"
                        : probe.exitCode() != 0
                                ? (firstLine(probe.stderrTail()).isEmpty() ? "exit " + probe.exitCode() : firstLine(probe.stderrTail()))
                        : !probe.answerFound() ? "the answer did not contain the expected text"
                        : "exit " + probe.exitCode());
            }
            if (probe.transcript() != null) row.put("transcript", probe.transcript().toString());
        } catch (Exception failure) {
            row.put("status", "failed");
            row.put("error", clip(OseerLog.redact(failure.getClass().getSimpleName() + ": " + failure.getMessage())));
        }
    }

    private static Set<String> rosterProfiles(UserConfig user) {
        Set<String> names = new LinkedHashSet<>();
        if (user.policy() == null) return names;
        user.policy().roles().values().forEach(spec -> names.addAll(spec.profiles()));
        return names;
    }

    /** First non-blank line, redacted and clipped: a version string, not a transcript. */
    static String firstLine(String text) {
        if (text == null) return "";
        for (String line : text.split("\\R")) {
            String stripped = line.strip();
            if (!stripped.isEmpty()) return clip(OseerLog.redact(stripped));
        }
        return "";
    }

    private static String clip(String text) {
        return text.length() > CLIP ? text.substring(0, CLIP) + "…" : text;
    }
}
