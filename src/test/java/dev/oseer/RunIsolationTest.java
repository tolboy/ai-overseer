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
            absoluteTaskPathRunsInWorktree(check, sandbox);
            setupRunsInFreshWorktree(check, sandbox);
            failedSetupIsRecordedInTheWorktree(check, sandbox);
            continueFindsRunInAnyWorktree(check, sandbox);
            submoduleIsNotALinkedWorktree(check, sandbox);
            continueRefusesAPath(check, sandbox);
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
        check.rejects("a trailing --isolation with no value is refused, not read as automatic",
                "--isolation requires a value",
                () -> RunIsolation.parseIsolation(new String[] {"run", "demo", "--isolation"}));
    }

    /**
     * The dashboard names a task by its absolute path in the checkout it previewed. The run
     * started through the real CLI must still read the task from the worktree it isolated
     * into, so its acceptance digest matches a run that named the task by id.
     */
    private void absoluteTaskPathRunsInWorktree(Check check, Path sandbox) throws Exception {
        Path project = repo(sandbox, "absolute-task", true);
        Path home = Files.createDirectories(sandbox.resolve("absolute-task-home"));
        Path absolute = project.resolve(".oseer/tasks/demo.yaml").toAbsolutePath();
        Map<String, Object> byPath = oseer(project, home, "run", absolute.toString(),
                "--run-id", "abs-1", "--prepare", "off", "--no-wait-for-gate", "--no-orca-gate", "--quiet");
        check.eq("a run named by absolute path isolates: " + byPath, true, byPath.get("isolated"));
        Path worktree = Path.of(String.valueOf(byPath.get("worktree")));
        check.that("into another directory", !worktree.toAbsolutePath().normalize()
                .equals(project.toAbsolutePath().normalize()));
        Map<String, Object> byId = oseer(project, home, "run", "demo",
                "--run-id", "id-1", "--prepare", "off", "--no-wait-for-gate", "--no-orca-gate", "--quiet");
        check.eq("a run named by id joins the same worktree", worktree.toString(), byId.get("worktree"));
        Map<String, Object> pathSummary = Json.parseObject(Files.readString(
                worktree.resolve(".oseer/runs/abs-1/task-run.json")));
        Map<String, Object> idSummary = Json.parseObject(Files.readString(
                worktree.resolve(".oseer/runs/id-1/task-run.json")));
        check.that("the run named by path has an acceptance digest",
                pathSummary.get("acceptance_sha256") instanceof String);
        check.eq("which is the one the worktree's own task file gives",
                idSummary.get("acceptance_sha256"), pathSummary.get("acceptance_sha256"));
        check.that("and no run evidence lands in the checkout the operator is standing in",
                !Files.exists(project.resolve(".oseer/runs/abs-1")));

        Path outside = sandbox.resolve("outside-task.yaml");
        Files.writeString(outside, Files.readString(absolute).replace("id: demo", "id: elsewhere"));
        Path mapped = RunIsolation.taskFileIn(project, worktree, outside);
        check.eq("a task file outside the project is copied into the worktree's tasks",
                worktree.resolve(".oseer/tasks/outside-task.yaml").toAbsolutePath().normalize(), mapped);
        Files.writeString(outside, "changed\n");
        check.rejects("and a different file of that name already there is refused, not overwritten",
                "outside the project",
                () -> RunIsolation.taskFileIn(project, worktree, outside));
    }

    /** `oseer run` cuts a fresh worktree; the project's setup runs there, as `oseer do` does. */
    private void setupRunsInFreshWorktree(Check check, Path sandbox) throws Exception {
        Path project = repo(sandbox, "setup-ok", false);
        Files.writeString(project.resolve(".oseer/project.yaml"), projectYaml("setup-ok")
                + "setup: [\"echo prepared> setup-ran.txt\"]\n");
        Path home = Files.createDirectories(sandbox.resolve("setup-ok-home"));
        Map<String, Object> result = oseer(project, home, "run", "demo",
                "--run-id", "setup-1", "--prepare", "off", "--no-wait-for-gate", "--no-orca-gate", "--quiet");
        Path worktree = Path.of(String.valueOf(result.get("worktree")));
        check.eq("the run made the worktree: " + result, "created", result.get("isolation"));
        check.that("and ran the project setup in it",
                Files.isRegularFile(worktree.resolve("setup-ran.txt")));
        check.that("not in the checkout it started from",
                !Files.exists(project.resolve("setup-ran.txt")));
    }

    private void failedSetupIsRecordedInTheWorktree(Check check, Path sandbox) throws Exception {
        Path project = repo(sandbox, "setup-bad", false);
        Files.writeString(project.resolve(".oseer/project.yaml"), projectYaml("setup-bad")
                + "setup: [\"exit 3\"]\n");
        Path home = Files.createDirectories(sandbox.resolve("setup-bad-home"));
        Path published = sandbox.resolve("setup-bad-worktree.txt");
        Map<String, Object> result = oseer(project, home,
                Map.of("OSEER_UI_WORKTREE_FILE", published.toString()), "run", "demo",
                "--run-id", "setup-2", "--prepare", "off", "--no-wait-for-gate", "--no-orca-gate", "--quiet");
        check.eq("a failed setup stops the run before any agent: " + result,
                "run_preflight_failed", result.get("reason"));
        check.that("and says which command failed: " + result,
                String.valueOf(result.get("message")).contains("exit 3"));
        Path worktree = project.resolveSibling(project.getFileName() + "-worktrees").resolve("w-demo");
        check.that("its decision waits in the worktree the run would have used",
                Files.isRegularFile(worktree.resolve(".oseer/runs/setup-2/decision.json")));
        check.that("not in the checkout it started from",
                !Files.exists(project.resolve(".oseer/runs/setup-2")));
        // Round-2 review M1: the launcher learns the worktree even though setup failed in it.
        check.eq("the failure names the worktree, as a finished run does",
                worktree.toString(), result.get("worktree"));
        check.eq("and the worktree file was published before setup ran",
                worktree.toRealPath().toString(),
                Files.isRegularFile(published) ? Files.readString(published).strip() : null);

        Path stale = repo(sandbox, "setup-stale", false);
        Files.writeString(stale.resolve(".oseer/project.yaml"), projectYaml("setup-stale")
                + "setup: [\"echo ran> setup-ran.txt\"]\n");
        Map<String, Object> refused = oseer(stale, Files.createDirectories(sandbox.resolve("setup-stale-home")),
                Map.of("OSEER_UI_EXPECTED_WORKTREE", sandbox.resolve("not-this-one").toString()),
                "run", "demo", "--run-id", "stale-1", "--prepare", "off", "--no-wait-for-gate",
                "--no-orca-gate", "--quiet");
        check.eq("a stale preview is refused: " + refused, "preview_stale", refused.get("reason"));
        check.that("before the project's setup commands run",
                !Files.exists(stale.resolveSibling(stale.getFileName() + "-worktrees")
                        .resolve("w-demo").resolve("setup-ran.txt")));
    }

    /** Nothing points from the checkout to an isolated run; continuing it still finds it. */
    private void continueFindsRunInAnyWorktree(Check check, Path sandbox) throws Exception {
        Path project = repo(sandbox, "continue-found", true);
        Path custom = sandbox.resolve("continue-found-elsewhere");
        git(project, "worktree", "add", "-q", "-b", "elsewhere", custom.toString());
        Path run = custom.resolve(".oseer/runs/run-elsewhere");
        Files.createDirectories(run);
        Files.writeString(run.resolve("run.json"),
                Json.write(Map.of("run_id", "run-elsewhere", "task_id", "demo")) + "\n");
        RunIsolation.Decision continued = decide(project, "another-name",
                new RunIsolation.Request(false, "git", "HEAD", "run-elsewhere"));
        check.that("continuing from the checkout finds the worktree holding the run", continued.isolated());
        check.eq("whatever that worktree is called",
                custom.toRealPath(), continued.worktree().toRealPath());
        check.that("and cuts no new one", !Files.exists(project.resolveSibling(
                project.getFileName() + "-worktrees").resolve("w-another-name")));
    }

    private void submoduleIsNotALinkedWorktree(Check check, Path sandbox) throws Exception {
        Path submodule = Files.createDirectories(sandbox.resolve("parent/sub"));
        Files.writeString(submodule.resolve(".git"), "gitdir: ../.git/modules/sub\n");
        check.that("a submodule's .git file is not a linked worktree",
                !RunIsolation.isLinkedWorktree(submodule));
        Path linked = Files.createDirectories(sandbox.resolve("linked"));
        Files.writeString(linked.resolve(".git"), "gitdir: C:\\repo\\.git\\worktrees\\linked\n");
        check.that("a worktree's .git file is, with either separator",
                RunIsolation.isLinkedWorktree(linked));
    }

    private void continueRefusesAPath(Check check, Path sandbox) throws Exception {
        Path project = repo(sandbox, "continue-path", true);
        check.rejects("--continue takes a run id, never a path", "needs a run id",
                () -> decide(project, "demo", new RunIsolation.Request(false, "git", "HEAD", "../escape")));
    }

    /** One real `oseer` process in {@code cwd}; its last stdout line parsed as JSON. */
    private static Map<String, Object> oseer(Path cwd, Path home, String... args) throws Exception {
        return oseer(cwd, home, Map.of(), args);
    }

    /** As {@link #oseer(Path, Path, String...)}, with extra environment for the process. */
    private static Map<String, Object> oseer(Path cwd, Path home, Map<String, String> env, String... args)
            throws Exception {
        List<String> command = new ArrayList<>(List.of(javaExecutable(), "-cp", absoluteClassPath(),
                "dev.oseer.Main"));
        command.addAll(List.of(args));
        // The automatic choice takes Orca whenever the Orca app is running on this machine: the
        // run then cut its worktree into the user's real Orca workspaces folder and these checks,
        // which expect a sibling git worktree, failed (2026-12-12). Ask for git unless the test
        // names a placement itself.
        if (args.length > 0 && "run".equals(args[0]) && List.of(args).stream()
                .noneMatch(arg -> arg.equals("--isolation") || arg.equals("--in-place") || arg.equals("--no-worktree"))) {
            command.addAll(List.of("--isolation", "git"));
        }
        Path stdout = Files.createTempFile("oseer-run-isolation-out-", ".txt");
        Path stderr = Files.createTempFile("oseer-run-isolation-err-", ".txt");
        try {
            ProcessBuilder builder = new ProcessBuilder(command).directory(cwd.toFile())
                    .redirectOutput(stdout.toFile()).redirectError(stderr.toFile());
            builder.environment().put("OSEER_CONFIG_HOME", home.toAbsolutePath().normalize().toString());
            builder.environment().remove("OSEER_UI_EXPECTED_WORKTREE");
            builder.environment().remove("OSEER_UI_WORKTREE_FILE");
            builder.environment().putAll(env);
            Process process = builder.start();
            process.getOutputStream().close();
            if (!process.waitFor(180, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IllegalStateException("oseer " + String.join(" ", args) + " timed out");
            }
            String out = Files.readString(stdout).strip();
            int start = out.lastIndexOf("\n{");
            String json = start >= 0 ? out.substring(start + 1) : out;
            if (!json.startsWith("{")) {
                throw new IllegalStateException("oseer " + String.join(" ", args) + " printed no report: "
                        + out + " / " + Files.readString(stderr));
            }
            return Json.parseObject(json);
        } finally {
            Files.deleteIfExists(stdout);
            Files.deleteIfExists(stderr);
        }
    }

    private static String javaExecutable() {
        boolean windows = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
        return Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
    }

    private static String absoluteClassPath() {
        List<String> entries = new ArrayList<>();
        for (String entry : System.getProperty("java.class.path")
                .split(java.util.regex.Pattern.quote(java.io.File.pathSeparator))) {
            if (!entry.isBlank()) entries.add(Path.of(entry).toAbsolutePath().normalize().toString());
        }
        return String.join(java.io.File.pathSeparator, entries);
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
