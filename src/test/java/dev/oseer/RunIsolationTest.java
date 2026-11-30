package dev.oseer;

import dev.oseer.execution.Isolation;
import dev.oseer.json.Json;
import dev.oseer.process.ProcessRunner;
import dev.oseer.run.RunIsolation;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code oseer run} must not edit the checkout the operator is standing in unless
 * {@code --in-place} was explicit.
 */
public final class RunIsolationTest implements Suite {
    @Override public String name() { return "run isolation"; }

    @Override public void run(Check check) throws Exception {
        Path sandbox = Files.createTempDirectory("oseer-run-isolation-");
        try {
            isolatesAwayFromMain(check, sandbox);
            inPlaceStaysOnMain(check, sandbox);
            secondAskJoinsWorktree(check, sandbox);
            uncommittedContractIsSeeded(check, sandbox);
            notARepositoryIsRefused(check, sandbox);
            continueStaysWithEvidence(check, sandbox);
            continueJoinsRecordedWorktree(check, sandbox);
            parseFlags(check);
        } finally {
            // worktrees under the sandbox hold locks; best-effort cleanup is enough.
        }
    }

    private void isolatesAwayFromMain(Check check, Path sandbox) throws Exception {
        Path project = repo(sandbox, "isolated", true);
        Path marker = project.resolve("src/a.txt");
        Files.writeString(marker, "original\n");
        git(project, "add", "-A");
        git(project, "commit", "-qm", "touch");

        RunIsolation.Decision decision = decide(project, "demo", inPlace(false));
        check.that("a run on main is isolated", decision.isolated());
        check.eq("and records that it made the worktree", "created", decision.placement().reason());
        check.eq("using git when Orca is not running", "git", decision.backend());
        check.that("the worktree is a different directory", !project.equals(decision.worktree()));
        check.that("outside the repository, not inside its blast radius",
                !decision.worktree().toAbsolutePath().normalize()
                        .startsWith(project.toAbsolutePath().normalize()));
        check.that("the worktree exists", Files.isDirectory(decision.worktree()));
        check.that("and has the committed file",
                Files.isRegularFile(decision.worktree().resolve("src/a.txt")));

        Files.writeString(decision.worktree().resolve("src/a.txt"), "edited in worktree\n");
        check.eq("the branch the operator is on is untouched",
                "original\n", Files.readString(marker));
        ProcessRunner.Result status = new ProcessRunner().run(
                List.of("git", "status", "--short"), project, Duration.ofSeconds(30));
        check.eq("and git status in the checkout stays clean", "", status.stdout().strip());
    }

    private void inPlaceStaysOnMain(Check check, Path sandbox) throws Exception {
        Path project = repo(sandbox, "inplace", true);
        RunIsolation.Decision decision = decide(project, "demo", inPlace(true));
        check.that("--in-place is not isolated", !decision.isolated());
        check.eq("and says so", "in_place", decision.placement().reason());
        check.eq("on the tree it was given", project, decision.worktree());
        check.that("no sibling worktree home is required",
                !Files.exists(project.resolveSibling(project.getFileName() + "-worktrees")));
    }

    private void secondAskJoinsWorktree(Check check, Path sandbox) throws Exception {
        Path project = repo(sandbox, "join", true);
        RunIsolation.Decision first = decide(project, "demo", inPlace(false));
        RunIsolation.Decision again = decide(project, "demo", inPlace(false));
        check.eq("a second run of the same task joins the worktree", "already_isolated",
                again.placement().reason());
        check.eq("at the same path", first.worktree(), again.worktree());
    }

    private void uncommittedContractIsSeeded(Check check, Path sandbox) throws Exception {
        Path project = repo(sandbox, "seed", false);
        RunIsolation.Decision decision = decide(project, "demo", inPlace(false));
        check.that("isolation still happens when .oseer is uncommitted", decision.isolated());
        check.that("the fresh worktree does not yet have the contract",
                !Files.isRegularFile(decision.worktree().resolve(".oseer/project.yaml")));
        RunIsolation.seedProjectConfig(project, decision.worktree());
        check.that("seeding copies project.yaml",
                Files.isRegularFile(decision.worktree().resolve(".oseer/project.yaml")));
        check.that("and the task file the run was asked to execute",
                Files.isRegularFile(decision.worktree().resolve(".oseer/tasks/demo.yaml")));
        check.eq("without inventing a runs directory",
                false, Files.isDirectory(decision.worktree().resolve(".oseer/runs")));
    }

    private void notARepositoryIsRefused(Check check, Path sandbox) throws Exception {
        Path bare = sandbox.resolve("not-a-repo");
        Files.createDirectories(bare.resolve(".oseer/tasks"));
        Files.writeString(bare.resolve(".oseer/project.yaml"), projectYaml("bare"));
        check.rejects("a directory that is not a repository is refused, not run in place",
                "not a Git repository",
                () -> decide(bare, "demo", inPlace(false)));
    }

    private void continueStaysWithEvidence(Check check, Path sandbox) throws Exception {
        Path project = repo(sandbox, "continue-here", true);
        Path run = project.resolve(".oseer/runs/run-in-place");
        Files.createDirectories(run);
        Files.writeString(run.resolve("run.json"),
                Json.write(Map.of("run_id", "run-in-place", "task_id", "demo")) + "\n");
        RunIsolation.Decision decision = decide(project, "demo",
                new RunIsolation.Request(false, "git", "HEAD", "run-in-place"));
        check.that("continuing an in-place run does not cut a new worktree", !decision.isolated());
        check.eq("and stays on the tree that holds the evidence", project, decision.worktree());
    }

    private void continueJoinsRecordedWorktree(Check check, Path sandbox) throws Exception {
        Path project = repo(sandbox, "continue-recorded", true);
        RunIsolation.Decision first = decide(project, "demo", inPlace(false));
        Path run = first.worktree().resolve(".oseer/runs/run-isolated");
        Files.createDirectories(run);
        Map<String, Object> reservation = new LinkedHashMap<>();
        reservation.put("run_id", "run-isolated");
        reservation.put("task_id", "demo");
        reservation.put("worktree", first.worktree().toString());
        Files.writeString(run.resolve("run.json"), Json.write(reservation) + "\n");
        // Pointer also written on the starting checkout, the way a later lookup from main works.
        Path pointer = project.resolve(".oseer/runs/run-isolated");
        Files.createDirectories(pointer);
        Files.writeString(pointer.resolve("run.json"), Json.write(reservation) + "\n");
        RunIsolation.Decision continued = decide(project, "demo",
                new RunIsolation.Request(false, "git", "HEAD", "run-isolated"));
        check.that("a recorded worktree is isolated", continued.isolated());
        check.eq("and is the worktree the earlier run used", first.worktree(), continued.worktree());
    }

    private void parseFlags(Check check) {
        check.that("--in-place is isolation opt-out",
                RunIsolation.parseInPlace(new String[] {"run", "demo", "--in-place"}));
        check.that("--no-worktree is the same opt-out do already accepted",
                RunIsolation.parseInPlace(new String[] {"run", "demo", "--no-worktree"}));
        check.that("the default is to isolate",
                !RunIsolation.parseInPlace(new String[] {"run", "demo"}));
        check.eq("an explicit git backend is accepted", "git",
                RunIsolation.parseIsolation(new String[] {"run", "demo", "--isolation", "git"}));
        check.rejects("an unknown backend is refused before a run starts",
                "--isolation must be git, orca",
                () -> RunIsolation.parseIsolation(new String[] {"run", "demo", "--isolation", "none"}));
    }

    private static RunIsolation.Decision decide(Path project, String taskId, RunIsolation.Request request)
            throws Exception {
        return RunIsolation.decide(new ProcessRunner(), project, taskId, request);
    }

    private static RunIsolation.Request inPlace(boolean inPlace) {
        return new RunIsolation.Request(inPlace, "git", "HEAD", null);
    }

    private static Path repo(Path sandbox, String name, boolean commitContract) throws Exception {
        Path project = sandbox.resolve(name);
        Files.createDirectories(project.resolve("src"));
        Files.createDirectories(project.resolve(".oseer/tasks"));
        Files.writeString(project.resolve("src/a.txt"), "x\n");
        Files.writeString(project.resolve(".oseer/project.yaml"), projectYaml(name));
        Files.writeString(project.resolve(".oseer/tasks/demo.yaml"), """
                version: 1
                id: demo
                goal: Add a Settings button
                risk: low
                scope: code
                """);
        git(project, "init", "-q", "-b", "main", ".");
        git(project, "config", "user.email", "test@example.invalid");
        git(project, "config", "user.name", "test");
        if (commitContract) {
            git(project, "add", "-A");
        } else {
            git(project, "add", "src");
        }
        git(project, "commit", "-qm", "base");
        return project;
    }

    private static String projectYaml(String name) {
        return """
                version: 1
                project: %s
                base_ref: HEAD
                checks:
                  fast: ["echo ok"]
                scopes:
                  code: ["src"]
                defaults:
                  checks: fast
                """.formatted(name);
    }

    private static void git(Path cwd, String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));
        ProcessRunner.Result result = new ProcessRunner().run(command, cwd, Duration.ofSeconds(30));
        if (!result.ok()) {
            throw new IllegalStateException(String.join(" ", command) + " failed: " + result.stderr());
        }
    }
}
