package dev.oseer.cli;

import dev.oseer.approval.StatusCommand;
import dev.oseer.config.ConfigLoader;
import dev.oseer.dashboard.RunTimeline;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Runs in this checkout whose controller is still working (#45).
 *
 * <p>{@code oseer status} used to answer {@code decisions: []} thirty seconds into a run, so a
 * person supervising three loops had to find run ids with {@code ls .oseer/runs} and tail
 * narration logs. A run is in flight when its reservation ({@code run.json}) names a
 * controller process that is still alive and no summary ({@code task-run.json}) has been
 * written yet. The stage and role come from the same projection the dashboard's run view
 * reads, so the terminal and the browser cannot disagree about what is running.</p>
 *
 * <p>A read only: nothing here takes a lease, writes a file or signals a process.</p>
 */
public final class ActiveRuns {
    public static final Set<String> IN_FLIGHT = Set.of("starting", "running");

    private ActiveRuns() {}

    public static List<Map<String, Object>> in(Path checkout) {
        Path runs = checkout.resolve(".oseer/runs");
        if (!Files.isDirectory(runs, LinkOption.NOFOLLOW_LINKS)) return List.of();
        List<Path> directories;
        try (var entries = Files.list(runs)) {
            directories = entries
                    .filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> Files.isRegularFile(path.resolve("run.json"), LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> !Files.exists(path.resolve("task-run.json"), LinkOption.NOFOLLOW_LINKS))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .toList();
        } catch (IOException unreadable) {
            return List.of();
        }
        List<Map<String, Object>> active = new ArrayList<>();
        for (Path directory : directories) {
            Map<String, Object> row = describe(checkout, directory.getFileName().toString());
            if (row != null) active.add(row);
        }
        return active;
    }

    /** The run's live row, or null when it is not in flight (finished, stopped or unknown). */
    public static Map<String, Object> describe(Path checkout, String runId) {
        Map<String, Object> timeline = timeline(checkout, runId);
        if (timeline == null || !IN_FLIGHT.contains(String.valueOf(timeline.get("state")))) return null;
        return row(checkout, timeline, Instant.now());
    }

    public static Map<String, Object> timeline(Path checkout, String runId) {
        try {
            return RunTimeline.read(checkout, runId);
        } catch (RunTimeline.NotFound | IOException | RuntimeException missing) {
            return null;
        }
    }

    public static Map<String, Object> row(Path checkout, Map<String, Object> timeline, Instant now) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("worktree", checkout.toAbsolutePath().normalize().toString());
        row.put("run_id", timeline.get("run_id"));
        row.put("task_id", timeline.get("task_id"));
        row.put("state", timeline.get("state"));
        if (timeline.get("started_at") instanceof String started) {
            row.put("started_at", started);
            try {
                row.put("elapsed_seconds", Math.max(0L,
                        Duration.between(Instant.parse(started), now).toSeconds()));
            } catch (RuntimeException unparsable) {
                // An unreadable start time costs only the elapsed figure.
            }
        }
        List<?> steps = timeline.get("steps") instanceof List<?> list ? list : List.of();
        long finished = 0;
        Map<?, ?> current = null;
        for (Object item : steps) {
            if (!(item instanceof Map<?, ?> step)) continue;
            if ("running".equals(step.get("status"))) current = step;
            else finished++;
        }
        row.put("stages_finished", finished);
        if (current != null) {
            Map<String, Object> stage = new LinkedHashMap<>();
            for (String key : List.of("stage", "attempt", "kind", "role", "profile", "vendor", "model", "started_at")) {
                if (current.get(key) != null) stage.put(key, current.get(key));
            }
            row.put("current", stage);
        } else {
            row.put("current", null);
        }
        return row;
    }

    /** What a command prints and the exit code it returns. */
    public record Result(int exit, Map<String, Object> report) {}

    /**
     * {@code oseer status} with the runs still in flight beside the decisions.
     *
     * <p>A run that has not reached a gate yet has no decision, so {@code status <run-id>}
     * for it is not {@code unknown_run}: it answers with the run's live row.</p>
     */
    public static Result status(StatusCommand command, Path cwd, String[] args) throws IOException {
        Path start = cwd.toAbsolutePath().normalize();
        StatusCommand.Outcome outcome = command.run(start, args);
        Map<String, Object> report = new LinkedHashMap<>(outcome.report());
        boolean ok = outcome.ok();
        String runId = positional(args);
        Path project = new ConfigLoader().locateProjectRoot(start).orElse(null);
        if (runId != null) {
            Map<String, Object> live = project == null ? null : describe(project, runId);
            if (live != null && !ok && "unknown_run".equals(report.get("code"))) {
                report = new LinkedHashMap<>();
                report.put("ok", true);
                report.put("project", project.toString());
                ok = true;
            }
            if (live != null) report.put("active_run", live);
        } else if (ok) {
            List<Map<String, Object>> active = new ArrayList<>();
            boolean acrossWorktrees = false;
            for (String argument : args) if (argument.equals("--worktrees")) acrossWorktrees = true;
            if (acrossWorktrees) {
                try {
                    for (Path worktree : command.worktrees(start)) active.addAll(in(worktree));
                } catch (IOException | InterruptedException unlisted) {
                    if (unlisted instanceof InterruptedException) Thread.currentThread().interrupt();
                    if (project != null) active.addAll(in(project));
                }
            } else if (project != null) {
                active.addAll(in(project));
            }
            report.put("active_runs", active);
        }
        return new Result(ok ? 0 : 1, report);
    }

    /**
     * {@code oseer wait <run-id>}: block until the run leaves flight (reaches its gate, stops,
     * or loses its controller), then report where it ended. A read: it never starts, retries
     * or answers anything. Exit 0 when the run is no longer in flight, 1 when the timeout
     * passed first, 2 when no such run exists in this checkout.
     */
    public static Result waitFor(Path cwd, String[] args) throws IOException, InterruptedException {
        String runId = null;
        for (int index = 1; index < args.length; index++) {
            if (args[index].equals("--timeout-minutes") || args[index].equals("--interval-seconds")) {
                index++;
            } else if (args[index].startsWith("-")) {
                throw new IllegalArgumentException("wait: unknown argument '" + args[index] + "'");
            } else if (runId == null) {
                runId = args[index];
            } else {
                throw new IllegalArgumentException("wait takes one run id");
            }
        }
        if (runId == null) throw new IllegalArgumentException("wait requires a run id");
        long timeoutSeconds = longOption(args, "--timeout-minutes", 60, 0, 24 * 60) * 60;
        long intervalSeconds = longOption(args, "--interval-seconds", 10, 1, 600);
        Path project = new ConfigLoader().findProjectRoot(cwd.toAbsolutePath().normalize());
        long deadline = System.nanoTime() + Duration.ofSeconds(timeoutSeconds).toNanos();
        while (true) {
            Map<String, Object> timeline = timeline(project, runId);
            Map<String, Object> result = new LinkedHashMap<>();
            if (timeline == null) {
                result.put("ok", false);
                result.put("code", "unknown_run");
                result.put("run_id", runId);
                result.put("message", "no run " + runId + " in " + project
                        + "; the run may live in another worktree (oseer status --worktrees)");
                return new Result(2, result);
            }
            String state = String.valueOf(timeline.get("state"));
            boolean settled = !IN_FLIGHT.contains(state);
            if (settled || System.nanoTime() >= deadline) {
                result.put("ok", settled);
                result.put("run_id", runId);
                result.put("state", state);
                if (!settled) {
                    result.put("code", "wait_timeout");
                    result.put("active_run", row(project, timeline, Instant.now()));
                }
                for (String key : List.of("task_id", "reason", "next_action", "next_step", "decision_state")) {
                    if (timeline.get(key) != null) result.put(key, timeline.get(key));
                }
                return new Result(settled ? 0 : 1, result);
            }
            long remainingMillis = Math.max(1L, (deadline - System.nanoTime()) / 1_000_000L);
            Thread.sleep(Math.min(Duration.ofSeconds(intervalSeconds).toMillis(), remainingMillis));
        }
    }

    private static String positional(String[] args) {
        for (int index = 1; index < args.length; index++) {
            if (!args[index].startsWith("-")) return args[index];
        }
        return null;
    }

    private static long longOption(String[] args, String name, long fallback, long min, long max) {
        for (int index = 1; index < args.length; index++) {
            if (!args[index].equals(name)) continue;
            if (index + 1 >= args.length) throw new IllegalArgumentException(name + " needs a value");
            long value;
            try {
                value = Long.parseLong(args[index + 1]);
            } catch (NumberFormatException notANumber) {
                throw new IllegalArgumentException(name + " must be a whole number");
            }
            if (value < min || value > max) {
                throw new IllegalArgumentException(name + " must be between " + min + " and " + max);
            }
            return value;
        }
        return fallback;
    }
}
