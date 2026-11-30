package dev.oseer.run;

import dev.oseer.core.Platform;
import dev.oseer.execution.Isolation;
import dev.oseer.execution.orca.OrcaClient;
import dev.oseer.execution.orca.OrcaIsolation;
import dev.oseer.git.GitWorktreeIsolation;
import dev.oseer.process.ProcessRunner;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;

/**
 * Git repository initialization, worktree isolation backend selection, branch resolution,
 * and fresh-worktree setup execution for {@link DoCommand}.
 */
final class DoIsolation {

    private DoIsolation() {}

    static String branchToIsolateFrom(ProcessRunner processes, Path project, String baseRef)
            throws Isolation.IsolationException {
        if (!"HEAD".equals(baseRef)) return baseRef;
        try {
            ProcessRunner.Result current = processes.run(
                    List.of("git", "rev-parse", "--abbrev-ref", "HEAD"), project,
                    Duration.ofSeconds(30));
            String branch = current.ok() ? current.stdout().strip() : "";
            if (branch.isEmpty() || "HEAD".equals(branch)) {
                throw new Isolation.IsolationException("detached_head",
                        "HEAD is detached in " + project + ", so there is no branch to cut a "
                                + "worktree from. Check out a branch, or pass --base-ref <branch>.");
            }
            return branch;
        } catch (Isolation.IsolationException already) {
            throw already;
        } catch (Exception notAskable) {
            throw new Isolation.IsolationException("detached_head",
                    "could not read the current branch of " + project + ": " + notAskable.getMessage());
        }
    }

    static Isolation isolationFor(ProcessRunner processes, DoCommand.Options options, Path project) {
        return isolationFor(processes, options.isolation(), project);
    }

    /**
     * The same backend choice {@code oseer do} makes, so {@code oseer run} cannot quietly
     * pick a different isolation story. An explicit {@code --isolation} that cannot be
     * honoured fails; automatic uses Orca when it is up, otherwise Git.
     */
    static Isolation isolationFor(ProcessRunner processes, String isolation, Path project) {
        String asked = isolation == null ? "" : isolation.toLowerCase(Locale.ROOT);
        if ("git".equals(asked)) return new GitWorktreeIsolation(processes);
        if ("orca".equals(asked)) return new OrcaIsolation(processes);
        if (!asked.isEmpty()) {
            throw new IllegalArgumentException("--isolation must be git, orca or omitted for "
                    + "automatic; got '" + isolation + "'");
        }
        boolean orcaUp = Boolean.TRUE.equals(
                new OrcaClient(processes).status(project).get("available"));
        return orcaUp ? new OrcaIsolation(processes) : new GitWorktreeIsolation(processes);
    }

    static void initializeRepository(ProcessRunner processes, Path project) throws Exception {
        Duration limit = Duration.ofSeconds(60);
        for (List<String> command : List.of(
                List.of("git", "init", "-q", "-b", "main", "."),
                List.of("git", "add", "-A"))) {
            ProcessRunner.Result result = processes.run(command, project, limit);
            if (!result.ok()) {
                throw new IOException(String.join(" ", command) + " failed: " + result.stderr().strip());
            }
        }
        ProcessRunner.Result committed = processes.run(List.of("git", "commit", "-q",
                "--allow-empty", "-m", "oseer: baseline before automated work"), project, limit);
        if (!committed.ok()) {
            throw new IOException("git commit failed: " + committed.stderr().strip()
                    + " (set user.name and user.email, or run git init yourself)");
        }
    }

    static String runSetup(ProcessRunner processes, Progress progress, List<String> commands, Path root)
            throws Exception {
        if (commands.isEmpty()) return null;
        progress.line("setup " + String.join(", ", commands));
        for (String command : commands) {
            ProcessRunner.Result result = processes.run(Platform.shellCommand(command), root, Duration.ofMinutes(20));
            progress.line("      " + (result.ok() ? "ok" : "FAILED") + "  "
                    + Progress.elapsed(result.durationMillis()) + "  " + command);
            if (!result.ok()) {
                String tail = result.stderr().isBlank() ? result.stdout() : result.stderr();
                return "setup command `" + command + "` failed in " + root + " with exit "
                        + result.exitCode() + ". Its output ended with: "
                        + (tail.length() <= 600 ? tail.strip()
                            : tail.substring(tail.length() - 600).strip());
            }
        }
        return null;
    }
}
