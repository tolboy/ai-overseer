package dev.oseer.run;

import dev.oseer.execution.Isolation;
import dev.oseer.git.GitWorktreeIsolation;
import dev.oseer.json.Json;
import dev.oseer.core.Platform;
import dev.oseer.process.ProcessRunner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Isolation for {@code oseer run}.
 *
 * {@code oseer do} has always cut a worktree so the implementer does not edit the branch
 * the operator is looking at. {@code oseer run} used to work in whatever directory it was
 * started in, including a project's {@code main} checkout when Orca was absent. That
 * default is the unsafe one: a missing desktop app is not consent to edit the tree you
 * are standing in. {@code --in-place} remains the explicit opt-out.
 *
 * A run that is already inside a Git linked worktree, or that continues a previous run's
 * recorded worktree, joins that tree rather than cutting another.
 */
public final class RunIsolation {

    private RunIsolation() {}

    public record Request(boolean inPlace, String isolation, String baseRef, String continueFrom) {
        public Request {
            if (baseRef == null || baseRef.isBlank()) baseRef = "HEAD";
        }
    }

    public record Decision(Isolation.Placement placement, String backend, Path project) {
        public Path worktree() { return placement.path(); }
        public boolean isolated() { return placement.isolated(); }
    }

    public static Decision decide(ProcessRunner processes, Path project, String taskId, Request request)
            throws Exception {
        Path root = project.toAbsolutePath().normalize();
        if (request.inPlace()) {
            return new Decision(Isolation.Placement.inPlace(root), "none", root);
        }

        if (request.continueFrom() != null && !request.continueFrom().isBlank()
                && !safeRunId(request.continueFrom())) {
            throw new IllegalArgumentException("--continue needs a run id, not a path: '"
                    + request.continueFrom() + "'");
        }
        Decision continued = continueInRecordedWorktree(root, request.continueFrom());
        if (continued == null) continued = continueInWorktreeHoldingRun(processes, root, request.continueFrom());
        if (continued != null) return continued;
        if (hasRunEvidence(root, request.continueFrom())) {
            // The previous run left its evidence in this tree (typically --in-place).
            // Cutting a new worktree would abandon that candidate.
            boolean isolated = isLinkedWorktree(root);
            return new Decision(
                    isolated
                            ? new Isolation.Placement(true, root, currentBranch(processes, root),
                                    "already_isolated")
                            : Isolation.Placement.inPlace(root),
                    isolated ? "git" : "none",
                    root);
        }

        if (isLinkedWorktree(root)) {
            return new Decision(new Isolation.Placement(true, root, currentBranch(processes, root),
                    "already_isolated"), "git", root);
        }

        if (!Files.isDirectory(root.resolve(".git")) && !Files.isRegularFile(root.resolve(".git"))) {
            throw new Isolation.IsolationException("isolation_not_a_repository",
                    root + " is not a Git repository, so there is nothing to cut a worktree from. "
                            + "Pass --in-place to run in this directory as it stands.");
        }
        String isolateFrom = DoIsolation.branchToIsolateFrom(processes, root, request.baseRef());
        Isolation isolation = DoIsolation.isolationFor(processes, request.isolation(), root);
        String backend = isolation instanceof GitWorktreeIsolation ? "git" : "orca";
        String name = "w-" + (taskId == null || taskId.isBlank() ? "run" : taskId);
        Isolation.Placement placement = isolation.isolate(root, name, isolateFrom);
        return new Decision(placement, backend, root);
    }

    /**
     * A fresh {@code git worktree} only has what the branch committed. Project contracts often
     * live only on disk ({@code .oseer/project.yaml} and {@code .oseer/tasks/}), so a run
     * that isolated would otherwise fail to find the task it was asked to run. Runs and other
     * evidence stay in the tree that created them.
     *
     * <p>Only files the worktree lacks are copied, and only {@code project.yaml} and
     * {@code tasks/*.yaml}. An uncommitted edit to a file the branch already tracks (a raised
     * budget, an added check) is not carried over, and nothing else under {@code .oseer}, such
     * as visual QA scenarios, is seeded: commit those before an isolated run, or run with
     * {@code --in-place}. A task named by a path outside the project is copied in; see
     * {@link #taskFileIn}.
     */
    public static void seedProjectConfig(Path project, Path worktree) throws IOException {
        Path from = project.toAbsolutePath().normalize();
        Path to = worktree.toAbsolutePath().normalize();
        if (from.equals(to)) return;
        Path sourceOverseer = from.resolve(".oseer");
        Path targetOverseer = to.resolve(".oseer");
        if (!Files.isDirectory(sourceOverseer)) return;
        copyIfMissing(sourceOverseer.resolve("project.yaml"), targetOverseer.resolve("project.yaml"));
        Path sourceTasks = sourceOverseer.resolve("tasks");
        if (!Files.isDirectory(sourceTasks)) return;
        Path targetTasks = targetOverseer.resolve("tasks");
        try (Stream<Path> files = Files.list(sourceTasks)) {
            List<Path> tasks = files
                    .filter(path -> Files.isRegularFile(path) && path.getFileName().toString().endsWith(".yaml"))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .toList();
            for (Path task : tasks) {
                copyIfMissing(task, targetTasks.resolve(task.getFileName()));
            }
        }
    }

    /**
     * The task file a run in {@code worktree} should load, given the one the selector named
     * in {@code project}.
     *
     * The dashboard always names a task by its absolute path in the checkout it was
     * previewed from. Reloading that path after isolating would keep the main checkout's
     * file: its path is then not {@code .oseer/tasks/<id>.yaml} relative to the worktree, so
     * the acceptance digest stops matching its config snapshot (and a budget-only edit is no
     * longer recognised on {@code --continue}), and on Windows a worktree on another drive
     * cannot even be relativised against it. A file inside the project maps to the same
     * relative path in the worktree, copied when the worktree does not have it yet. A file
     * outside the project is copied to {@code .oseer/tasks/} in the worktree, and refused
     * when a different file of that name is already there.
     */
    public static Path taskFileIn(Path project, Path worktree, Path taskFile) throws IOException {
        Path from = project.toAbsolutePath().normalize();
        Path to = worktree.toAbsolutePath().normalize();
        Path task = taskFile.toAbsolutePath().normalize();
        if (from.equals(to)) return task;
        Path relative = null;
        if (task.startsWith(from)) {
            relative = from.relativize(task);
        } else {
            try {
                Path realFrom = from.toRealPath();
                Path realTask = task.toRealPath();
                if (realTask.startsWith(realFrom)) relative = realFrom.relativize(realTask);
            } catch (IOException unresolvable) {
                // Not provably inside the project; treat it as an outside file below.
            }
        }
        boolean inside = relative != null;
        if (!inside) relative = Path.of(".oseer", "tasks", task.getFileName().toString());
        Path target = to.resolve(relative).normalize();
        if (!target.startsWith(to)) {
            throw new IOException("task file " + task + " does not map into the worktree " + to);
        }
        if (!Files.exists(target)) {
            Files.createDirectories(target.getParent());
            Files.copy(task, target, StandardCopyOption.COPY_ATTRIBUTES);
        } else if (!inside && Files.mismatch(task, target) != -1) {
            throw new Isolation.IsolationException("isolation_task_conflict",
                    "the task file " + task + " is outside the project, and the worktree already has a "
                            + "different " + Platform.relativePortablePath(to, target)
                            + ". Move the task into .oseer/tasks/ or remove the worktree's copy.");
        }
        return target;
    }

    /** A project {@code setup:} command failed in a freshly cut worktree. */
    public static final class SetupFailed extends IOException {
        public SetupFailed(String message) { super(message); }
    }

    /** {@code project.yaml} {@code setup:} in a worktree this run just created. */
    public static String runSetup(ProcessRunner processes, Progress progress, List<String> commands, Path root)
            throws Exception {
        return DoIsolation.runSetup(processes, progress, commands, root);
    }

    /**
     * A Git linked worktree: {@code .git} is a file whose {@code gitdir:} points into the main
     * repository's {@code worktrees/}. A submodule also has a {@code .git} file, pointing into
     * {@code modules/}; running in one is not running in an isolated tree.
     */
    public static boolean isLinkedWorktree(Path project) {
        Path git = project.resolve(".git");
        if (!Files.isRegularFile(git)) return false;
        try {
            String text = Files.readString(git).strip();
            if (!text.startsWith("gitdir:")) return false;
            String gitdir = text.substring("gitdir:".length()).strip().replace('\\', '/');
            Path parent = Path.of(gitdir).getParent();
            return parent != null && parent.getFileName() != null
                    && "worktrees".equals(parent.getFileName().toString());
        } catch (IOException | RuntimeException unreadable) {
            return false;
        }
    }

    /** A run id is a name, never a path: no separators, no {@code ..}. */
    static boolean safeRunId(String runId) {
        return runId != null && SAFE_RUN_ID.matcher(runId).matches() && !runId.contains("..");
    }

    private static final java.util.regex.Pattern SAFE_RUN_ID =
            java.util.regex.Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._-]{0,159}");

    /**
     * An isolated run keeps its evidence in the worktree it ran in, and nothing is written to
     * the checkout it was started from. Continuing it from that checkout therefore finds it
     * by looking for the run's directory in each of the repository's worktrees, which also
     * finds a worktree whose name Orca suffixed.
     */
    static Decision continueInWorktreeHoldingRun(ProcessRunner processes, Path project, String continueFrom) {
        if (!safeRunId(continueFrom)) return null;
        if (hasRunEvidence(project, continueFrom)) return null;
        List<Path> worktrees;
        try {
            ProcessRunner.Result listed = new dev.oseer.git.GitRepository(project, processes)
                    .git(List.of("worktree", "list", "--porcelain"));
            if (!listed.ok()) return null;
            worktrees = dev.oseer.approval.StatusCommand.parseWorktreePorcelain(listed.stdout());
        } catch (Exception unlisted) {
            return null;
        }
        Path current = project.toAbsolutePath().normalize();
        for (Path candidate : worktrees) {
            Path target = candidate.toAbsolutePath().normalize();
            if (target.equals(current) || !hasRunEvidence(target, continueFrom)) continue;
            return new Decision(new Isolation.Placement(true, target, null, "already_isolated"), "git", current);
        }
        return null;
    }

    /**
     * The worktree a previous run recorded, when it is still a directory. Missing or stale
     * records fall through so the caller can isolate (or stay) from the current tree.
     */
    static Decision continueInRecordedWorktree(Path project, String continueFrom) {
        if (continueFrom == null || continueFrom.isBlank()) return null;
        Path recorded = readRecordedWorktree(project, continueFrom);
        if (recorded == null || !Files.isDirectory(recorded)) return null;
        Path current = project.toAbsolutePath().normalize();
        Path target = recorded.toAbsolutePath().normalize();
        if (current.equals(target)) {
            boolean isolated = isLinkedWorktree(current);
            return new Decision(
                    isolated
                            ? new Isolation.Placement(true, current, null, "already_isolated")
                            : Isolation.Placement.inPlace(current),
                    isolated ? "git" : "none",
                    current);
        }
        boolean isolated = isLinkedWorktree(target) || !target.equals(current);
        return new Decision(
                new Isolation.Placement(isolated, target, null,
                        isolated ? "already_isolated" : "in_place"),
                isolated ? "git" : "none",
                current);
    }

    static Path readRecordedWorktree(Path project, String runId) {
        if (!safeRunId(runId)) return null;
        Path runDirectory = project.resolve(".oseer/runs").resolve(runId);
        for (String file : List.of("task-run.json", "run.json")) {
            Path path = runDirectory.resolve(file);
            if (!Files.isRegularFile(path)) continue;
            try {
                Map<String, Object> json = Json.parseObject(Files.readString(path));
                Object value = json.get("worktree");
                if (value instanceof String text && !text.isBlank()) return Path.of(text);
            } catch (Exception unreadable) {
                // A damaged receipt is not a worktree; isolation decides from the checkout.
            }
        }
        return null;
    }

    static boolean hasRunEvidence(Path project, String runId) {
        if (!safeRunId(runId)) return false;
        Path directory = project.resolve(".oseer/runs").resolve(runId);
        return Files.isRegularFile(directory.resolve("run.json"))
                || Files.isRegularFile(directory.resolve("task-run.json"));
    }

    private static void copyIfMissing(Path source, Path target) throws IOException {
        if (!Files.isRegularFile(source) || Files.exists(target)) return;
        Files.createDirectories(target.getParent());
        Files.copy(source, target, StandardCopyOption.COPY_ATTRIBUTES);
    }

    private static String currentBranch(ProcessRunner processes, Path project) {
        try {
            return DoIsolation.branchToIsolateFrom(processes, project, "HEAD");
        } catch (Exception unknown) {
            return null;
        }
    }

    public static boolean parseInPlace(String[] args) {
        for (String argument : args) {
            if ("--in-place".equals(argument) || "--no-worktree".equals(argument)) return true;
        }
        return false;
    }

    public static String parseIsolation(String[] args) {
        for (int index = 0; index < args.length; index++) {
            if ("--isolation".equals(args[index])) {
                // A trailing flag is a mistake, not a request for the automatic choice.
                if (index + 1 >= args.length) {
                    throw new IllegalArgumentException("--isolation requires a value: git or orca");
                }
                String value = args[index + 1];
                String asked = value.toLowerCase(Locale.ROOT);
                if (!asked.equals("git") && !asked.equals("orca")) {
                    throw new IllegalArgumentException("--isolation must be git, orca or omitted; got '"
                            + value + "'");
                }
                return asked;
            }
        }
        return null;
    }
}
