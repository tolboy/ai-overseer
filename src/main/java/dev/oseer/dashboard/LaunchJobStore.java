package dev.oseer.dashboard;

import dev.oseer.approval.ApprovalStore;
import dev.oseer.approval.HumanDecision;
import dev.oseer.core.OseerLog;
import dev.oseer.json.Json;
import dev.oseer.json.JsonFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Persistence, worktree resolution, log tailing/redaction, and view rendering for
 * {@link RunLauncher} jobs.
 */
final class LaunchJobStore {

    private static final OseerLog LOG = OseerLog.of(LaunchJobStore.class);

    private LaunchJobStore() {}

    /** Best-effort. Live launch and drive keep running when the disk write fails. */
    static void persist(RunLauncher.Job job) {
        try {
            write(job);
        } catch (IOException failure) {
            LOG.debug("Failed to persist launcher job " + job.id, failure);
        }
    }

    /** Attach refuses the request when the record cannot be written. */
    static void persistRequired(RunLauncher.Job job) throws IOException {
        write(job);
    }

    private static void write(RunLauncher.Job job) throws IOException {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("id", job.id);
        record.put("kind", job.kind);
        record.put("label", job.label);
        record.put("project", job.project.toString());
        record.put("steps", (long) job.chain.size());
        record.put("worktree", job.worktree.toString());
        record.put("step", (long) job.step);
        record.put("run_id", job.runId);
        record.put("state", job.state);
        record.put("exit_code", job.exit == null ? null : (long) job.exit);
        record.put("started_at", job.started.toString());
        record.put("ended_at", job.ended == null ? null : job.ended.toString());
        record.put("note", job.note);
        Files.createDirectories(job.dir);
        JsonFile.writeAtomically(job.dir.resolve(RunLauncher.JOB_RECORD), record);
    }

    static List<RunLauncher.Job> restore(Path home) {
        Path root = home.resolve("ui-jobs");
        if (!Files.isDirectory(root)) return List.of();
        List<RunLauncher.Job> found = new ArrayList<>();
        try (Stream<Path> dirs = Files.list(root)) {
            for (Path dir : dirs.toList()) {
                Path file = dir.resolve(RunLauncher.JOB_RECORD);
                if (!Files.isRegularFile(file)) continue;
                RunLauncher.Job job = readJobRecord(dir, file);
                if (job != null) found.add(job);
            }
        } catch (IOException unreadable) {
            LOG.debug("Failed to list persisted launcher jobs in " + root, unreadable);
            return List.of();
        }
        found.sort(Comparator.comparing(job -> job.started));
        return found.subList(Math.max(0, found.size() - RunLauncher.MAX_JOBS), found.size());
    }

    private static RunLauncher.Job readJobRecord(Path dir, Path file) {
        try {
            Map<String, Object> r = Json.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            String id = String.valueOf(r.get("id"));
            if (!id.equals(dir.getFileName().toString()) || !id.matches("job-[0-9a-f]{10}")) return null;
            Path project = Path.of(String.valueOf(r.get("project")));
            if (!project.isAbsolute()) return null;
            int steps = r.get("steps") instanceof Number n ? Math.max(0, Math.min(16, n.intValue())) : 0;
            List<List<String>> chain = new ArrayList<>();
            for (int i = 0; i < steps; i++) chain.add(List.of());
            String runId = r.get("run_id") instanceof String text && RunTimeline.RUN_ID.matcher(text).matches()
                    ? text : null;
            RunLauncher.Job job = new RunLauncher.Job(id, String.valueOf(r.get("kind")),
                    String.valueOf(r.get("label")), project, dir, chain, runId,
                    Instant.parse(String.valueOf(r.get("started_at"))));
            Path worktree = reportedWorktree(r.get("worktree"));
            if (worktree != null) job.worktree = worktree;
            locateWorktree(job);
            job.step = r.get("step") instanceof Number n ? Math.max(0, Math.min(steps, n.intValue())) : 0;
            job.exit = r.get("exit_code") instanceof Number n ? n.intValue() : null;
            job.ended = r.get("ended_at") instanceof String text ? Instant.parse(text) : null;
            job.note = r.get("note") instanceof String text ? text : null;
            String state = String.valueOf(r.get("state"));
            if ("running".equals(state)) {
                state = "stopped";
                job.note = "the dashboard restarted while this job ran; the run's own state is in its timeline";
                if (job.ended == null) {
                    job.ended = Instant.ofEpochMilli(Files.getLastModifiedTime(file).toMillis());
                }
            }
            job.state = Set.of("finished", "failed", "stopped", "cancelled").contains(state) ? state : "stopped";
            if (steps > 0) {
                recordResult(job, lastJson(dir.resolve("stdout-" + Math.min(job.step, steps - 1) + ".json")));
            }
            return job;
        } catch (Exception unreadable) {
            LOG.debug("Ignoring damaged job record " + file, unreadable);
            return null;
        }
    }

    static void recordResult(RunLauncher.Job job, Map<String, Object> result) {
        job.result = result;
        if (result == null) return;
        if (isolates(job)) {
            Path worktree = reportedWorktree(result.get("worktree"));
            if (worktree != null) job.worktree = worktree;
        }
        if (result.get("next_run") instanceof Map<?, ?> next) {
            if (Boolean.TRUE.equals(next.get("started"))) setRunId(job, next.get("run_id"));
            if (Boolean.FALSE.equals(next.get("ok"))) {
                Map<String, Object> failure = new LinkedHashMap<>();
                for (String key : List.of("ok", "code", "reason", "message", "next_action", "run_id")) {
                    if (next.containsKey(key)) failure.put(key, next.get(key));
                }
                job.result = failure;
            }
        } else {
            setRunId(job, result.get("run_id"));
        }
    }

    private static void setRunId(RunLauncher.Job job, Object value) {
        if (value instanceof String id && RunTimeline.RUN_ID.matcher(id).matches()) job.runId = id;
    }

    static void delete(Path file) {
        if (file == null) return;
        try {
            Files.deleteIfExists(file);
        } catch (IOException failure) {
            LOG.debug("Failed to delete scratch file " + file, failure);
        }
    }

    static Path reportedWorktree(Object value) {
        if (!(value instanceof String raw) || raw.isBlank()) return null;
        try {
            Path path = Path.of(raw.strip());
            if (path.isAbsolute()) return path.toRealPath();
        } catch (InvalidPathException | IOException failure) {
            LOG.debug("Ignoring invalid worktree path " + raw, failure);
        }
        return null;
    }

    static Path readWorktree(Path placement) {
        try {
            if (Files.isRegularFile(placement) && Files.size(placement) <= 8192) {
                return reportedWorktree(Files.readString(placement, StandardCharsets.UTF_8));
            }
        } catch (IOException failure) {
            LOG.debug("Failed to read worktree placement file " + placement, failure);
        }
        return null;
    }

    /** Both kinds the dashboard starts cut a worktree unless told --in-place. */
    static boolean isolates(RunLauncher.Job job) {
        return "do".equals(job.kind) || "run".equals(job.kind) || "review".equals(job.kind);
    }

    static void locateWorktree(RunLauncher.Job job) {
        if (!isolates(job)) return;
        Path root = readWorktree(job.dir.resolve("worktree.txt"));
        if (root != null) job.worktree = root;
    }

    static void deleteDryRun(Path project, String runId) {
        Path runs = project.resolve(".oseer/runs");
        if (!runId.endsWith("-plan") || !RunTimeline.RUN_ID.matcher(runId).matches() || !Files.isDirectory(runs)) {
            return;
        }
        List<Path> dirs;
        try {
            if (!runs.toRealPath().startsWith(project.toRealPath())) return;
        } catch (IOException unreadable) {
            LOG.debug("Skipping dry-run cleanup; cannot verify runs root " + runs, unreadable);
            return;
        }
        try (Stream<Path> list = Files.list(runs)) {
            dirs = list.filter(p -> p.getFileName().toString().equals(runId)
                    || p.getFileName().toString().startsWith(runId + "--")).toList();
        } catch (IOException unreadable) {
            LOG.debug("Failed to list dry-run directories in " + runs, unreadable);
            return;
        }
        for (Path dir : dirs) {
            try (Stream<Path> walk = Files.walk(dir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(LaunchJobStore::delete);
            } catch (IOException failure) {
                LOG.debug("Failed to clean dry-run directory " + dir, failure);
            }
        }
    }

    static Map<String, Object> runSummary(Path where, String runId) {
        try {
            Path file = where.resolve(".oseer").resolve("runs").resolve(runId).resolve("task-run.json");
            return Files.isRegularFile(file) ? Json.parseObject(Files.readString(file, StandardCharsets.UTF_8)) : Map.of();
        } catch (Exception unreadable) {
            LOG.debug("Failed to read run summary for " + runId, unreadable);
            return Map.of();
        }
    }

    static HumanDecision pending(Path project, String runId) {
        try {
            HumanDecision decision = new ApprovalStore(project).read(runId);
            return decision != null && decision.state() == HumanDecision.State.PENDING ? decision : null;
        } catch (Exception unreadable) {
            LOG.debug("Failed to read pending decision for " + runId, unreadable);
            return null;
        }
    }

    static Map<String, Object> lastJson(Path file) {
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8).strip();
            if (text.isEmpty()) return null;
            int start = text.lastIndexOf("\n{");
            return Json.parseObject(start < 0 ? text : text.substring(start + 1));
        } catch (Exception unreadable) {
            LOG.debug("Failed to parse trailing JSON object from " + file, unreadable);
            return null;
        }
    }

    static List<String> tail(Path file, int lines) {
        try {
            if (!Files.isRegularFile(file)) return List.of();
            ArrayDeque<String> recent = new ArrayDeque<>(lines);
            try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                for (String line; (line = reader.readLine()) != null; ) {
                    if (recent.size() == lines) recent.removeFirst();
                    recent.addLast(line);
                }
            }
            return List.copyOf(recent);
        } catch (Exception unreadable) {
            LOG.debug("Failed to tail narration file " + file, unreadable);
            return List.of();
        }
    }

    static List<String> redact(List<String> lines) {
        if (lines.isEmpty()) return List.of();
        String masked = RunTimeline.redact(String.join("\n", lines));
        return Stream.of(masked.split("\n", -1))
                .map(line -> RunLauncher.SECRETISH.matcher(line).replaceAll("[redacted]"))
                .map(line -> line.length() > 600 ? line.substring(0, 600) + "…" : line)
                .toList();
    }

    static Map<String, Object> summaryOf(RunLauncher.Job job) {
        locateWorktree(job);
        Path worktree = job.worktree;
        Instant end = job.ended == null ? Instant.now() : job.ended;
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", job.id);
        row.put("kind", job.kind);
        row.put("label", job.label);
        row.put("project", worktree.toString());
        row.put("home_project", job.project.toString());
        row.put("state", job.state);
        row.put("run_id", job.runId);
        row.put("exit_code", job.exit);
        row.put("started_at", job.started.toString());
        row.put("ended_at", job.ended == null ? null : job.ended.toString());
        row.put("elapsed_ms", Duration.between(job.started, end).toMillis());
        HumanDecision pending = !job.live() && job.runId != null ? pending(worktree, job.runId) : null;
        row.put("waiting", pending != null);
        // The run board offers its one-click answer only where the decision itself offers it.
        if (pending != null && pending.options().contains(HumanDecision.ADVANCE_TO_GATES)) {
            row.put("advance_to_gates", Map.of("updated_at", pending.updatedAt().toString()));
        }
        return row;
    }

    static Map<String, Object> viewOf(RunLauncher.Job job) {
        Map<String, Object> view = summaryOf(job);
        List<String> narration = new ArrayList<>();
        for (int step = 0; step < Math.max(1, job.chain.size()); step++) {
            narration.addAll(tail(job.dir.resolve("narration-" + step + ".log"), 2000));
        }
        List<String> masked = redact(narration);
        view.put("narration", masked.subList(Math.max(0, masked.size() - RunLauncher.TAIL_LINES), masked.size()));
        view.put("step", Math.min(job.step + 1, job.chain.size()));
        view.put("steps", job.chain.size());
        view.put("note", job.note);
        view.put("trust_coordinator", job.trust);
        Map<String, Object> result = job.result;
        if (result != null) {
            Map<String, Object> shown = new LinkedHashMap<>();
            for (String key : List.of("ok", "code", "reason", "next_action", "message", "next", "run_id")) {
                Object value = result.get(key);
                if (value instanceof Boolean flag) shown.put(key, flag);
                else if (value != null) shown.put(key, redact(List.of(String.valueOf(value))).get(0));
            }
            if (result.get("model_check") instanceof Map<?, ?> check
                    && check.get("results") instanceof List<?> rows) {
                List<Map<String, Object>> failedChecks = new ArrayList<>();
                for (Object raw : rows) {
                    if (raw instanceof Map<?, ?> row && Boolean.FALSE.equals(row.get("ok"))) {
                        Map<String, Object> item = new LinkedHashMap<>();
                        if (row.get("profile") != null) item.put("profile", String.valueOf(row.get("profile")));
                        if (row.get("code") != null) item.put("code", String.valueOf(row.get("code")));
                        failedChecks.add(item);
                    }
                }
                if (!failedChecks.isEmpty()) shown.put("failed_checks", failedChecks);
            }
            view.put("result", shown);
        }
        HumanDecision pending = job.runId == null || job.live() ? null : pending(job.worktree, job.runId);
        if (pending != null) {
            Map<String, Object> decision = new LinkedHashMap<>();
            decision.put("kind", pending.kind().name().toLowerCase(Locale.ROOT));
            decision.put("reason", redact(List.of(String.valueOf(pending.reason()))).get(0));
            Map<String, Object> pendingSummary = runSummary(job.worktree, job.runId);
            decision.put("options", DecisionPageRenderer.offeredOptions(pending.options(), pendingSummary));
            decision.put("task", pending.taskId());
            decision.put("updated_at", pending.updatedAt().toString());
            if (pending.expiresAt() != null) decision.put("expires_at", pending.expiresAt().toString());
            DecisionAdvice advice = DecisionAdvice.recommend(pending, pendingSummary);
            if (advice != null) decision.put("advice", advice.toMap());
            view.put("decision", decision);
        }
        return view;
    }
}
