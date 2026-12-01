package dev.oseer.role;

import dev.oseer.config.Profile;
import dev.oseer.core.Platform;
import dev.oseer.process.ProcessRunner;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.nio.file.Files;
import java.nio.file.Path;

/** The PATH probe `oseer doctor` runs over every profile never executes the profile's text. */
public final class ExecutableProbeTest implements Suite {
    @Override public String name() { return "executable-probe"; }

    @Override public void run(Check check) throws Exception {
        ProcessRunner processes = new ProcessRunner();
        check.that("a command on PATH is found", ExecutableProbe.isAvailable(processes,
                profile(Platform.isWindows() ? "cmd" : "sh")));
        check.that("an unknown command is not", !ExecutableProbe.isAvailable(processes,
                profile("oseer-no-such-command-4711")));
        if (Platform.isWindows()) return;
        // No slash in the command, or the probe takes the path branch and never reaches a shell.
        // The probe runs in the working directory, so the marker would land there.
        Path marker = Path.of("oseer-probe-pwned-4711").toAbsolutePath();
        Files.deleteIfExists(marker);
        try {
            check.that("shell text in a command is not found", !ExecutableProbe.isAvailable(processes,
                    profile("true;touch${IFS}oseer-probe-pwned-4711")));
            check.that("and is never run", !Files.exists(marker));
            check.that("a substitution is not run either", !ExecutableProbe.isAvailable(processes,
                    profile("$(touch${IFS}oseer-probe-pwned-4711)")));
            check.that("so nothing was written", !Files.exists(marker));
        } finally {
            Files.deleteIfExists(marker);
        }
    }

    private static Profile profile(String command) {
        return Profile.parse("""
                version: 1
                profile: probe
                role: reviewer
                vendor: probe
                command: '%s'
                read_only: true
                args: ["{{prompt_file}}"]
                limits:
                  wall_clock_minutes: 5
                """.formatted(command), "probe.yaml");
    }
}
