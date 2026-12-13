package dev.oseer.dashboard;

import dev.oseer.approval.HumanDecision;
import dev.oseer.core.Maps;
import dev.oseer.core.OseerLog;
import dev.oseer.core.Preconditions;
import dev.oseer.json.Json;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Starts {@code oseer do}, {@code run}, {@code approve} and {@code land} for the browser.
 *
 * <p>Delegates argument validation/building to {@link LaunchCommandBuilder}, repo inspection
 * and preview fingerprinting to {@link LaunchFingerprinter}, and job persistence/views to
 * {@link LaunchJobStore}.
 */
public final class RunLauncher implements AutoCloseable {

    private static final OseerLog LOG = OseerLog.of(RunLauncher.class);

    static final Set<String> RISKS = Set.of("low", "medium", "high");
    static final Set<String> PREPARE = Set.of("off", "auto", "always");
    static final Set<String> CONTINUING = Set.of("retry", "switch", "advance", "apply", "replan", "proceed",
            "advance-to-gates");
    static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9._-]{0,79}");
    static final Pattern SCOPE = Pattern.compile("[A-Za-z0-9_./*-][A-Za-z0-9_./*, -]{0,399}");
    static final Pattern EFFORT = Pattern.compile("[a-z]{1,16}");
    static final Pattern MODEL = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:/@+-]{0,199}");
    static final Pattern SECRETISH = Pattern.compile(
            "(?i)(sk-[A-Za-z0-9_-]{8,}|xai-[A-Za-z0-9_-]{8,}|gh[pousr]_[A-Za-z0-9]{8,}|bearer\\s+[A-Za-z0-9._-]{8,}"
                    + "|(api[_-]?key|token|secret|password)\\s*[=:]\\s*\\S+)");
    static final int MAX_JOBS = 50;
    public static final String JOB_RECORD = "job.json";
    static final int TAIL_LINES = 120;
    static final Duration PREVIEW_TTL = Duration.ofMinutes(15);
    static final Duration PREVIEW_TIMEOUT = Duration.ofMinutes(3);
    static final Duration CANCEL_GRACE = Duration.ofSeconds(20);

    /** A refusal the browser shows by code; the message never carries file contents. */
    public static final class Refused extends Exception {
        final String code;
        final int status;

        Refused(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }

        public String code() { return code; }
        public int status() { return status; }

        Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("ok", false);
            map.put("code", code);
            map.put("message", getMessage());
            return map;
        }
    }

    record Preview(String id, Path project, Path worktree, List<String> argv, String fingerprint, Instant created,
                   String kind, String runId, Path goalFile, String label, Path taskFile, String taskText) {
        Preview(String id, Path project, Path worktree, List<String> argv, String fingerprint, Instant created,
                String kind, String runId, Path goalFile, String label) {
            this(id, project, worktree, argv, fingerprint, created, kind, runId, goalFile, label, null, null);
        }
    }

    /**
     * A preview nobody started leaves nothing behind: its goal file, and the review contract it
     * drafted into the project's tasks while that contract is still exactly what it wrote.
     */
    private static void discard(Preview preview) {
        LaunchJobStore.delete(preview.goalFile());
        if (preview.taskFile() == null || preview.taskText() == null) return;
        try {
            if (Files.isRegularFile(preview.taskFile())
                    && Files.readString(preview.taskFile(), StandardCharsets.UTF_8).equals(preview.taskText())) {
                Files.deleteIfExists(preview.taskFile());
            }
        } catch (IOException kept) {
            // An unreadable or changed contract is left for the person.
        }
    }

    record PreviewInputs(String fingerprint, Set<Path> draftFiles) {}

    record Outcome(int exit, List<String> narration, Map<String, Object> result, Path worktree) {}

    static final class Job {
        final String id, kind, label;
        final Path project, dir;
        final Instant started;
        volatile Path worktree;
        Path inputFile;
        final List<List<String>> chain;
        int step;
        volatile Process process;
        volatile String runId;
        final CountDownLatch done = new CountDownLatch(1);
        volatile String state = "running";
        volatile Integer exit;
        volatile Instant ended;
        volatile boolean cancelled;
        volatile Map<String, Object> result;
        volatile String note;
        /** The person let the coordinator answer this run's decisions (at their own risk). */
        volatile boolean trust;
        /** How many decisions in a row the coordinator has answered for this chain. */
        volatile int autoDepth;

        Job(String id, String kind, String label, Path project, Path dir, List<List<String>> chain, String runId) {
            this(id, kind, label, project, dir, chain, runId, Instant.now());
        }

        Job(String id, String kind, String label, Path project, Path dir, List<List<String>> chain, String runId,
            Instant started) {
            this.id = id;
            this.kind = kind;
            this.label = label;
            this.project = project;
            this.dir = dir;
            this.chain = chain;
            this.runId = runId;
            this.started = started;
            this.worktree = project;
        }

        boolean live() { return "running".equals(state); }
        Map<String, Object> summary() { return summaryOf(this); }
        Map<String, Object> view() { return viewOf(this); }
    }

    private final Path home;
    private final List<String> command;
    private final Path defaultProject;
    private final Map<String, Job> jobs = new LinkedHashMap<>();
    private final Map<String, Preview> previews = new LinkedHashMap<>();
    private final SecureRandom random = new SecureRandom();
    private boolean closed;

    /** The dashboard's own Java and class path run the engine; tests pass a stand-in. */
    public RunLauncher(Path home, Path defaultProject) {
        this(home, defaultProject, List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", absoluteClasspath(), "dev.oseer.Main"));
    }

    public RunLauncher(Path home, Path defaultProject, List<String> command) {
        this.home = Preconditions.requireNonNull(home, "home").toAbsolutePath().normalize();
        this.defaultProject = defaultProject == null ? null : defaultProject.toAbsolutePath().normalize();
        this.command = List.copyOf(Preconditions.requireNonNull(command, "command"));
        for (Job restored : LaunchJobStore.restore(this.home)) {
            jobs.put(restored.id, restored);
        }
    }

    private static String absoluteClasspath() {
        return String.join(File.pathSeparator, Stream.of(
                        System.getProperty("java.class.path").split(Pattern.quote(File.pathSeparator), -1))
                .map(entry -> Path.of(entry).toAbsolutePath().normalize().toString())
                .toList());
    }

    // ---------------------------------------------------------------- inspect & preview

    public Map<String, Object> inspect(Map<String, Object> payload) throws Refused {
        Path project = project(payload.get("project"));
        Map<String, Object> view = LaunchFingerprinter.inspect(project);
        view.put("busy", busy(project) != null);
        view.put("default", project.equals(defaultProject));
        return view;
    }

    static List<String> tasks(Path project) {
        return LaunchFingerprinter.tasks(project);
    }

    Path project(Object raw) throws Refused {
        return LaunchFingerprinter.project(raw, defaultProject);
    }

    /**
     * The profiles of this cast, fallbacks included, whose newest recorded check failed. A
     * preview makes no paid calls, so it used to say "Ready" while the run's pre-run check was
     * about to stop on a profile already known to be signed out or out of quota (PR #70 live
     * review L1). This is what was last recorded, not a new check.
     */
    List<Map<String, Object>> lastFailedChecks(List<Map<String, Object>> cast) {
        List<Map<String, Object>> warnings = new ArrayList<>();
        Map<String, Map<String, Object>> receipts;
        try {
            receipts = dev.oseer.execution.CheckEvidence.current(home, dev.oseer.config.UserConfig.load(home));
        } catch (Exception unreadable) {
            return warnings;
        }
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (Map<String, Object> row : cast) {
            if (row.get("skipped") != null) continue;
            List<String> names = new ArrayList<>();
            if (row.get("profile") instanceof String primary) names.add(primary);
            if (row.get("fallbacks") instanceof List<?> fallbacks) for (Object name : fallbacks) names.add(String.valueOf(name));
            for (String name : names) {
                Map<String, Object> receipt = receipts.get(name);
                if (receipt == null || Boolean.TRUE.equals(receipt.get("ok")) || !seen.add(name)) continue;
                Map<String, Object> warning = new LinkedHashMap<>();
                warning.put("stage", row.get("stage"));
                warning.put("profile", name);
                warning.put("fallback", !name.equals(row.get("profile")));
                warning.put("code", receipt.get("code"));
                if (receipt.get("checked_at") != null) warning.put("checked_at", receipt.get("checked_at"));
                warnings.add(warning);
            }
        }
        return warnings;
    }

    public Map<String, Object> preview(Map<String, Object> payload) throws Refused {
        String kind = LaunchCommandBuilder.string(payload.get("kind"), "do");
        Map<String, Object> params = Maps.copyMap(payload.get("params"));
        Path project = project(params.get("project"));
        String runId = newRunId();
        LaunchCommandBuilder.PreviewCommand built = LaunchCommandBuilder.buildPreview(
                kind, params, project, runId, scratchPath(), task -> tasks(project).contains(task), home);

        if (built.goalFile() != null) {
            scratch();
            write(built.goalFile(), built.goalText());
        }
        if (built.taskFile() != null) {
            // A drafted review contract lives with the project's other tasks, so a decision's
            // continuation (`run <task> --continue`) still finds it after the preview. Writing it
            // into a checkout a run is working in changes that run's contract and stops it as
            // contract_mutated, so the write happens only while nothing else owns the checkout.
            if (busy(project) != null) {
                throw new Refused(409, "project_busy", "a run is working in this project; review it when that run stops");
            }
            try (var owned = dev.oseer.execution.WorktreeLease.acquire(project, runId)) {
                Files.createDirectories(built.taskFile().getParent());
                Files.writeString(built.taskFile(), built.taskText(), StandardCharsets.UTF_8);
            } catch (dev.oseer.execution.WorktreeLease.Refused owned) {
                throw new Refused(409, "project_busy", "another Overseer run owns this checkout; review it when that run stops");
            } catch (IOException failed) {
                throw new Refused(500, "task_not_written", "the review contract could not be written");
            }
        }
        List<String> dry = new ArrayList<>(built.argv());
        dry.add("--dry-run");
        dry.set(dry.indexOf("--run-id") + 1, runId + "-plan");

        Map<Path, PreviewInputs> before = LaunchFingerprinter.previewInputs(
                home, project, built.argv(), built.goalFile(), built.draftedTask(),
                built.draftedTask() != null && !LaunchCommandBuilder.flag(params, "in_place"));
        Outcome outcome;
        try {
            outcome = execute(project, dry, PREVIEW_TIMEOUT);
        } catch (Refused failure) {
            LaunchJobStore.delete(built.goalFile());
            LaunchJobStore.delete(built.taskFile());
            throw failure;
        }

        Path worktree = outcome.worktree() == null ? project : outcome.worktree();
        boolean drySucceeded = outcome.exit() == 0 && outcome.result() != null
                && Boolean.TRUE.equals(outcome.result().get("ok"));
        boolean succeeded = drySucceeded;
        if (LaunchFingerprinter.inputsChanged(home, before, project, project, built.argv(), built.goalFile())
                || (!project.equals(worktree) && LaunchFingerprinter.inputsChanged(
                        home, before, project, worktree, built.argv(), built.goalFile()))) {
            LaunchJobStore.delete(built.goalFile());
            throw new Refused(409, "preview_stale",
                    "the project, the policy or the task changed since the preview; preview again");
        }

        String stop = wouldStop(outcome.result());
        String warning = routingWarning(outcome.result());
        if (warning != null && (stop == null || stop.equals(warning))) stop = null;
        ModelDrift.Result models = ModelDrift.check(params, outcome.result());
        String unresolved = unresolvedSelection(params, models);
        Map<String, Object> budgetPlan = budgetPlan(outcome.result());
        boolean budgetInsufficient = budgetPlan != null
                && Boolean.FALSE.equals(budgetPlan.get("sufficient_for_success"));
        // Drift and an unresolved row explain a dry run that otherwise succeeded, or a
        // preflight stop. They must not rename a failed dry run.
        boolean explain = drySucceeded || stop != null;
        if (stop != null || (explain && unresolved != null) || (drySucceeded && models.refused())
                || (drySucceeded && budgetInsufficient)) {
            succeeded = false;
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("ok", succeeded);
        if (!models.cast().isEmpty()) view.put("cast", models.cast());
        List<Map<String, Object>> failedChecks = lastFailedChecks(models.cast());
        if (!failedChecks.isEmpty()) view.put("check_warnings", failedChecks);
        if (budgetPlan != null) view.put("budget_plan", budgetPlan);
        if (stop != null) {
            view.put("dry_run_code", "preflight_stop");
            view.put("dry_run_message", withResolution(stop, outcome.result()));
        } else if (explain && unresolved != null) {
            view.put("dry_run_code", "selection_unresolved");
            view.put("dry_run_message", withResolution(unresolved, outcome.result()));
        } else if (drySucceeded && models.refused()) {
            view.put("model_drift", models.drift());
            view.put("dry_run_code", "model_drift");
            view.put("dry_run_message", withResolution(ModelDrift.describe(models.drift()), outcome.result()));
        } else if (drySucceeded && budgetInsufficient) {
            view.put("dry_run_code", "budget_insufficient");
            view.put("dry_run_message", withResolution(
                    "Call cap (" + budgetPlan.get("requested_cap") + ") cannot finish this "
                            + budgetPlan.get("minimum_success_calls")
                            + "-call chain. Raise budgets.max_role_runs to at least "
                            + budgetPlan.get("minimum_success_calls") + " in the task file.",
                    outcome.result()));
        } else if (warning != null && drySucceeded) {
            view.put("routing_warning", warning);
            view.put("dry_run_message", withResolution(warning, outcome.result()));
        }
        if (!models.unverified().isEmpty()) view.put("models_unverified", models.unverified());
        if (!models.skipped().isEmpty()) view.put("skipped", models.skipped());
        if (succeeded) {
            Preview preview = new Preview(token(), project, worktree, List.copyOf(built.argv()),
                    fingerprint(project, worktree, built.argv(), built.goalFile(), Set.of()),
                    Instant.now(), kind, runId, built.goalFile(), built.label(), built.taskFile(), built.taskText());
            storePreview(preview);
            view.put("preview_id", preview.id());
            view.put("expires_at", preview.created().plus(PREVIEW_TTL).toString());
        } else {
            LaunchJobStore.delete(built.goalFile());
            LaunchJobStore.delete(built.taskFile());
        }
        view.put("kind", kind);
        view.put("label", built.label());
        view.put("project", project.toString());
        view.put("worktree", worktree.toString());
        view.put("run_id", runId);
        view.put("command", display(built.argv()));
        view.put("plan", redact(outcome.narration()));
        view.put("dry_run_exit", outcome.exit());
        if (outcome.result() != null) {
            for (String key : List.of("code", "reason", "next_action", "decision_reason", "message")) {
                if (outcome.result().get(key) != null && !view.containsKey("dry_run_" + key)) {
                    view.put("dry_run_" + key, redact(List.of(String.valueOf(outcome.result().get(key)))).get(0));
                }
            }
        }
        view.put("busy", busy(project) != null || busy(worktree) != null);
        return view;
    }

    private void storePreview(Preview preview) throws Refused {
        synchronized (this) {
            if (closed) {
                discard(preview);
                throw new Refused(503, "launcher_disabled", "the launcher is off");
            }
            previews.values().removeIf(p -> {
                if (!p.created().plus(PREVIEW_TTL).isBefore(Instant.now())) return false;
                discard(p);
                return true;
            });
            while (previews.size() >= 20) {
                discard(previews.remove(previews.keySet().iterator().next()));
            }
            previews.put(preview.id(), preview);
        }
    }

    // ---------------------------------------------------------------- start / answer / land / attach / cancel

    public Map<String, Object> start(Map<String, Object> payload) throws Refused {
        if (!Boolean.TRUE.equals(payload.get("confirm"))) {
            throw new Refused(400, "confirmation_required", "confirm the plan before paid calls start");
        }
        String id = LaunchCommandBuilder.string(payload.get("preview_id"), "");
        Preview preview;
        synchronized (this) {
            preview = previews.remove(id);
        }
        if (preview == null) {
            throw new Refused(409, "preview_unknown", "preview again; this plan is unknown or was already started");
        }
        try {
            if (preview.created().plus(PREVIEW_TTL).isBefore(Instant.now())) {
                throw new Refused(409, "preview_stale", "the preview expired; preview again");
            }
            if (!fingerprint(preview.project(), preview.worktree(), preview.argv(), preview.goalFile(), Set.of())
                    .equals(preview.fingerprint())) {
                throw new Refused(409, "preview_stale",
                        "the project, the policy or the task changed since the preview; preview again");
            }
            return launch(preview.kind(), preview.label(), preview.project(), preview.worktree(),
                    List.of(preview.argv()), preview.runId(), preview.goalFile(),
                    Boolean.TRUE.equals(payload.get("trust_coordinator")), 0).view();
        } catch (Refused failure) {
            discard(preview);
            throw failure;
        }
    }

    public Map<String, Object> answer(Map<String, Object> payload) throws Refused {
        String named = payload.get("run_id") instanceof String text ? text : null;
        boolean trusted = Boolean.TRUE.equals(payload.get("trust_coordinator")) || trustedRun(named);
        return answer(payload, trusted, 0, "dashboard-launcher");
    }

    /** Whether an earlier job of this run was started with the coordinator trusted. */
    private synchronized boolean trustedRun(String runId) {
        if (runId == null) return false;
        for (Job job : jobs.values()) if (job.trust && runId.equals(job.runId)) return true;
        return false;
    }

    /** At most this many decisions in a row are answered without the person. */
    static final int MAX_COORDINATOR_ANSWERS = 4;

    /**
     * After a trusted job stops on a decision: answer it with the coordinator's recommendation
     * when the rules are sure, else leave it for the person with the reason on the job.
     */
    void coordinate(Job job) {
        if (job.runId == null || job.cancelled) return;
        try {
            Path where = job.worktree;
            HumanDecision pending = pending(where, job.runId);
            if (pending == null) return;
            Map<String, Object> summary = Map.of();
            Path file = where.resolve(".oseer").resolve("runs").resolve(job.runId).resolve("task-run.json");
            try {
                if (Files.isRegularFile(file)) summary = Json.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            } catch (Exception unreadable) {
                LOG.debug("Coordinator could not read " + file, unreadable);
            }
            DecisionAdvice advice = DecisionAdvice.recommend(pending, summary);
            if (advice == null) return;
            if (!advice.sure()) {
                job.note = "Coordinator left this decision to you: " + advice.reason();
            } else if (job.autoDepth >= MAX_COORDINATOR_ANSWERS) {
                job.note = "Coordinator stopped after " + MAX_COORDINATOR_ANSWERS
                        + " answers in a row; it would choose " + advice.option() + ": " + advice.reason();
            } else {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("project", where.toString());
                payload.put("run_id", job.runId);
                payload.put("decision", advice.option());
                payload.put("note", advice.note().isEmpty() ? "Coordinator (trusted): " + advice.reason() : advice.note());
                payload.put("confirm", true);
                // An expired gate is not confirmed for the person: its evidence may be stale, so an
                // accept past expiry is refused and the decision waits for them.
                payload.put("expected_updated_at", pending.updatedAt().toString());
                if (advice.finding() != null) payload.put("finding", advice.finding());
                payload.put("params", Map.of());
                answer(payload, true, job.autoDepth + 1, "coordinator");
                job.note = "Coordinator answered " + advice.option() + ": " + advice.reason();
            }
        } catch (Refused refused) {
            job.note = "Coordinator could not answer: " + refused.getMessage();
        } catch (RuntimeException failed) {
            LOG.debug("Coordinator failed for " + job.id, failed);
            job.note = "Coordinator could not answer: " + failed.getMessage();
        }
        LaunchJobStore.persist(job);
    }

    private Map<String, Object> answer(Map<String, Object> payload, boolean trust, int depth, String actor)
            throws Refused {
        Path project = project(payload.get("project"));
        String runId = LaunchCommandBuilder.optional(payload, "run_id", RunTimeline.RUN_ID, "run");
        if (runId == null) throw new Refused(400, "run_invalid", "name the run");
        HumanDecision pending = pending(project, runId);
        if (pending == null) throw new Refused(409, "decision_not_pending", "this run has no pending decision");

        LaunchCommandBuilder.AnswerCommand built = LaunchCommandBuilder.buildAnswer(
                payload, runId, pending, command.getFirst(), newRunId(), home, actor);
        if (built.requiresUnsupervised()) ensureDecisionUnsupervised(project, runId);
        Path noteFile = built.note().isEmpty() ? null : scratch().resolve("note-" + token() + ".txt");
        try {
            if (noteFile != null) {
                Files.writeString(noteFile, built.note(), StandardCharsets.UTF_8);
                built.chain().get(0).addAll(List.of("--note-file", noteFile.toString()));
            }
            String by = "coordinator".equals(actor) ? " · by coordinator" : "";
            return launch("answer", built.decision() + " · " + runId + by, project, project,
                    built.chain(), runId, noteFile, trust, depth).view();
        } catch (IOException failure) {
            LaunchJobStore.delete(noteFile);
            throw new Refused(503, "job_dir_unavailable", "cannot write the decision note");
        } catch (Refused failure) {
            LaunchJobStore.delete(noteFile);
            throw failure;
        }
    }

    private static void ensureDecisionUnsupervised(Path project, String runId) throws Refused {
        try (var supervision = DecisionPage.supervise(project, runId)) {
            if (supervision == null) {
                throw new Refused(409, "continuation_supervised",
                        "a process is already waiting; clear the stage overrides or stop that process before answering");
            }
        } catch (IOException unavailable) {
            throw new Refused(503, "continuation_unavailable", "cannot check who is supervising the decision");
        }
    }

    public Map<String, Object> land(Map<String, Object> payload) throws Refused {
        Path project = project(payload.get("project"));
        String runId = LaunchCommandBuilder.optional(payload, "run_id", RunTimeline.RUN_ID, "run");
        if (runId == null) throw new Refused(400, "run_invalid", "name the run");
        List<String> argv = LaunchCommandBuilder.buildLand(payload, runId);
        return launch("land", "land · " + runId, project, project, List.of(argv), runId, null).view();
    }

    public Map<String, Object> attach(Map<String, Object> payload) throws Refused {
        Path project = project(payload.get("project"));
        String runId = LaunchCommandBuilder.optional(payload, "run_id", RunTimeline.RUN_ID, "run");
        Path run = runId == null ? null : project.resolve(".oseer/runs").resolve(runId);
        if (run == null || (!Files.isRegularFile(run.resolve("run.json"))
                && !Files.isRegularFile(run.resolve("task-run.json")) && pending(project, runId) == null)) {
            throw new Refused(404, "run_unknown", "no such run in " + project);
        }
        Job job;
        synchronized (this) {
            if (closed) throw new Refused(503, "launcher_disabled", "the launcher is off");
            String id = "job-" + token().substring(0, 10);
            job = new Job(id, "attach", "attach · " + runId, project, home.resolve("ui-jobs").resolve(id),
                    List.of(), runId);
            job.state = pending(project, runId) != null ? "stopped" : "finished";
            job.ended = job.started;
        }
        // Publish only after the record is on disk. A swallowed write used to bump the
        // dashboard version for a job the next process could not restore.
        try {
            LaunchJobStore.persistRequired(job);
        } catch (IOException failure) {
            throw new Refused(503, "attach_not_saved", "the attachment could not be recorded");
        }
        synchronized (this) {
            if (closed) {
                LaunchJobStore.delete(job.dir.resolve(JOB_RECORD));
                throw new Refused(503, "launcher_disabled", "the launcher is off");
            }
            remember(job);
        }
        return job.view();
    }

    public Map<String, Object> cancel(Map<String, Object> payload) throws Refused {
        Job job;
        synchronized (this) {
            job = jobs.get(LaunchCommandBuilder.string(payload.get("job"), ""));
        }
        if (job == null) throw new Refused(404, "job_unknown", "no such job");
        requestCancel(job);
        return job.view();
    }

    // ---------------------------------------------------------------- views

    public synchronized List<Map<String, Object>> jobs() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Job job : jobs.values()) rows.add(0, job.summary());
        return rows;
    }

    public Map<String, Object> job(String id) throws Refused {
        Job job;
        synchronized (this) {
            job = jobs.get(id);
        }
        if (job == null) throw new Refused(404, "job_unknown", "no such job");
        return job.view();
    }

    public synchronized Path projectOf(String jobId) {
        Job job = jobs.get(jobId);
        if (job == null) return null;
        LaunchJobStore.locateWorktree(job);
        return job.worktree;
    }

    // ---------------------------------------------------------------- execution & lifecycle

    private Job launch(String kind, String label, Path project, Path worktree, List<List<String>> chain,
                       String runId, Path inputFile) throws Refused {
        return launch(kind, label, project, worktree, chain, runId, inputFile, false, 0);
    }

    private Job launch(String kind, String label, Path project, Path worktree, List<List<String>> chain,
                       String runId, Path inputFile, boolean trust, int depth) throws Refused {
        Job job;
        synchronized (this) {
            if (closed) throw new Refused(503, "launcher_disabled", "the launcher is off");
            Job other = busy(project);
            if (other == null && !worktree.equals(project)) other = busy(worktree);
            if (other != null) {
                throw new Refused(409, "project_busy", "job " + other.id + " is still running in this project");
            }
            String id = "job-" + token().substring(0, 10);
            Path dir = home.resolve("ui-jobs").resolve(id);
            try {
                Files.createDirectories(dir);
            } catch (IOException e) {
                throw new Refused(503, "job_dir_unavailable", "cannot create " + dir);
            }
            job = new Job(id, kind, label, project, dir, chain, runId);
            job.worktree = worktree;
            job.inputFile = inputFile;
            job.trust = trust;
            job.autoDepth = depth;
            remember(job);
        }
        LaunchJobStore.persist(job);
        Job running = job;
        Thread.ofPlatform().daemon(true).name("oseer-ui-" + job.id).start(() -> drive(running));
        return job;
    }

    private void remember(Job job) {
        jobs.put(job.id, job);
        while (jobs.size() > MAX_JOBS) {
            String oldest = jobs.keySet().stream()
                    .filter(id -> !id.equals(job.id) && !jobs.get(id).live())
                    .findFirst().orElse(null);
            if (oldest == null) break;
            jobs.remove(oldest);
        }
    }

    private void drive(Job job) {
        String terminal = "failed";
        try {
            for (int step = 0; step < job.chain.size() && !job.cancelled; step++) {
                List<String> argv = job.chain.get(step);
                if (!argv.isEmpty() && "@continue".equals(argv.get(0))) {
                    argv = continuation(job, argv);
                    if (argv == null) break;
                }
                Path out = job.dir.resolve("stdout-" + step + ".json");
                ProcessBuilder builder = new ProcessBuilder(LaunchCommandBuilder.concat(command, argv))
                        .directory(job.project.toFile())
                        .redirectOutput(out.toFile())
                        .redirectError(job.dir.resolve("narration-" + step + ".log").toFile());
                builder.environment().put("OSEER_CONFIG_HOME", home.toString());
                builder.environment().put("OSEER_UI_WORKTREE_FILE", job.dir.resolve("worktree.txt").toString());
                if (LaunchJobStore.isolates(job)) {
                    builder.environment().put("OSEER_UI_EXPECTED_WORKTREE", job.worktree.toString());
                }
                Process process;
                synchronized (job) {
                    if (job.cancelled) break;
                    process = builder.start();
                    job.process = process;
                    job.step = step;
                }
                try {
                    process.getOutputStream().close();
                } catch (IOException ignored) {
                    LOG.debug("Ignoring stdin close error for launcher job " + job.id, ignored);
                }
                LaunchJobStore.persist(job);
                int code = process.waitFor();
                job.exit = code;
                LaunchJobStore.recordResult(job, lastJson(out));
                if (code != 0) break;
            }
            LaunchJobStore.locateWorktree(job);
            // The answer was recorded but its next run did not start (a model check failed, the
            // contract was missing): say so, or the job reads as a quiet failure.
            if (job.result != null && job.result.get("next_run") instanceof Map<?, ?> next
                    && Boolean.FALSE.equals(next.get("ok"))) {
                Object why = next.get("message") != null ? next.get("message") : next.get("code");
                job.note = "The decision was recorded, but the next run did not start: " + why
                        + ". Start it again from the board.";
            }
            if (job.runId != null && pending(job.worktree, job.runId) != null) {
                terminal = "stopped";
            } else if (job.exit != null && job.exit == 0
                    && (job.result == null || !Boolean.FALSE.equals(job.result.get("ok")))) {
                terminal = "finished";
            }
        } catch (IOException | InterruptedException failure) {
            Preconditions.restoreInterrupt(failure);
            LOG.debug("Launcher job " + job.id + " interrupted or failed to launch", failure);
            job.note = failure.getClass().getSimpleName() + ": " + failure.getMessage();
        } finally {
            LaunchJobStore.delete(job.inputFile);
            synchronized (job) {
                job.ended = Instant.now();
                job.process = null;
                job.state = job.cancelled ? "cancelled" : terminal;
                LaunchJobStore.persist(job);
                job.done.countDown();
            }
            if (job.trust && "stopped".equals(job.state) && !closed) {
                Thread.ofVirtual().name("oseer-coordinator-" + job.id).start(() -> coordinate(job));
            }
        }
    }

    private List<String> continuation(Job job, List<String> spec) {
        Map<String, Object> approved = job.result;
        if (approved == null || !Boolean.TRUE.equals(approved.get("ok"))) return null;
        if (Boolean.TRUE.equals(approved.get("waiter"))) {
            job.note = "a process already waiting on this decision starts the next run";
            return null;
        }
        String task = spec.get(1);
        String from = spec.get(2);
        String next = spec.get(3);
        job.runId = next;
        List<String> argv = new ArrayList<>(List.of(
                "run", job.project.resolve(".oseer/tasks").resolve(task + ".yaml").toString(),
                "--continue", from, "--run-id", next, "--no-wait-for-gate", "--no-decision-page"));
        argv.addAll(spec.subList(4, spec.size()));
        return argv;
    }

    private Outcome execute(Path project, List<String> argv, Duration timeout) throws Refused {
        Path dir;
        try {
            dir = Files.createTempDirectory(scratch(), "preview-");
        } catch (IOException e) {
            throw new Refused(503, "preview_unavailable", "cannot write the preview");
        }
        Path out = dir.resolve("stdout.json");
        Path err = dir.resolve("narration.log");
        Path placement = dir.resolve("worktree.txt");
        Path worktree = null;
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder(LaunchCommandBuilder.concat(command, argv))
                    .directory(project.toFile())
                    .redirectOutput(out.toFile())
                    .redirectError(err.toFile());
            builder.environment().put("OSEER_CONFIG_HOME", home.toString());
            builder.environment().put("OSEER_UI_WORKTREE_FILE", placement.toString());
            process = builder.start();
            process.getOutputStream().close();
            if (!process.waitFor(timeout.toSeconds(), TimeUnit.SECONDS)) {
                throw new Refused(504, "preview_timeout",
                        "the dry run did not finish in " + timeout.toMinutes() + " minutes");
            }
            Map<String, Object> result = lastJson(out);
            if (result != null) worktree = LaunchJobStore.reportedWorktree(result.get("worktree"));
            if (worktree == null) worktree = LaunchJobStore.readWorktree(placement);
            return new Outcome(process.exitValue(), tail(err, 400), result, worktree);
        } catch (IOException e) {
            throw new Refused(503, "preview_unavailable", "the dry run could not start");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Refused(503, "preview_unavailable", "interrupted");
        } finally {
            if (process != null && process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
            if (worktree == null) worktree = LaunchJobStore.readWorktree(placement);
            deleteDryRun(worktree == null ? project : worktree, argv.get(argv.indexOf("--run-id") + 1));
            LaunchJobStore.delete(out);
            LaunchJobStore.delete(err);
            LaunchJobStore.delete(placement);
            LaunchJobStore.delete(dir);
        }
    }

    private void requestCancel(Job job) {
        Process process;
        synchronized (job) {
            if (!job.live() || job.cancelled) return;
            job.cancelled = true;
            process = job.process;
        }
        if (process != null) {
            List<ProcessHandle> descendants = process.descendants().toList();
            descendants.forEach(ProcessHandle::destroy);
            process.destroy();
            Thread.ofVirtual().start(() -> {
                try {
                    if (!process.waitFor(CANCEL_GRACE.toSeconds(), TimeUnit.SECONDS)) {
                        process.descendants().forEach(ProcessHandle::destroyForcibly);
                        process.destroyForcibly();
                    }
                    descendants.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
                    // Stop ends the run with TerminateProcess on Windows, which skips the gate's
                    // finally block: give back the write access it may have taken mid-gate.
                    process.waitFor(CANCEL_GRACE.toSeconds(), TimeUnit.SECONDS);
                    Path where = job.worktree != null ? job.worktree : job.project;
                    dev.oseer.gate.GateRunner.recoverReadOnly(where);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
        }
    }

    private Job busy(Path project) {
        synchronized (this) {
            for (Job job : jobs.values()) {
                if (!job.live()) continue;
                LaunchJobStore.locateWorktree(job);
                if (job.project.equals(project) || job.worktree.equals(project)) return job;
            }
        }
        return null;
    }

    private Path scratchPath() {
        return home.resolve("ui-jobs").resolve("previews");
    }

    private Path scratch() throws Refused {
        Path dir = scratchPath();
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new Refused(503, "job_dir_unavailable", "cannot create " + dir);
        }
        return dir;
    }

    private static void write(Path file, String text) throws Refused {
        try {
            Files.writeString(file, text + "\n", StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new Refused(503, "job_dir_unavailable", "cannot write the goal file");
        }
    }

    private String token() {
        byte[] bytes = new byte[12];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    String newRunId() {
        return "run-" + Long.toString(System.currentTimeMillis(), 36) + "-" + token().substring(0, 8);
    }

    @Override
    public void close() {
        List<Job> live;
        synchronized (this) {
            if (closed) return;
            closed = true;
            live = jobs.values().stream().filter(Job::live).toList();
            previews.values().forEach(RunLauncher::discard);
            previews.clear();
        }
        live.forEach(this::requestCancel);
        long deadline = System.nanoTime() + CANCEL_GRACE.toNanos();
        try {
            for (Job job : live) {
                if (!job.done.await(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) break;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            for (Job job : live) {
                Process process = job.process;
                if (process == null || !process.isAlive()) continue;
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
    }

    // ---- Package-private & public compatibility facades ----

    static List<String> overrides(Map<String, Object> params) throws Refused {
        return LaunchCommandBuilder.overrides(params, LaunchCommandBuilder.admittedStages(null, false));
    }

    /** A non-blank would_stop on the dry-run result, or on its summary map. */
    private static String wouldStop(Map<String, Object> result) {
        return fieldText(result, "would_stop");
    }

    private static String routingWarning(Map<String, Object> result) {
        return fieldText(result, "routing_warning");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> budgetPlan(Map<String, Object> result) {
        if (result == null) return null;
        if (result.get("budget_plan") instanceof Map<?, ?> plan) return (Map<String, Object>) plan;
        if (result.get("summary") instanceof Map<?, ?> summary
                && summary.get("budget_plan") instanceof Map<?, ?> plan) {
            return (Map<String, Object>) plan;
        }
        return null;
    }

    private static String fieldText(Map<String, Object> result, String key) {
        if (result == null) return null;
        String direct = stopText(result.get(key));
        if (direct != null) return direct;
        if (result.get("summary") instanceof Map<?, ?> summary) return stopText(summary.get(key));
        return null;
    }

    /** The dry run's resolution, appended once so the preview says why, not only the code. */
    private static String withResolution(String message, Map<String, Object> result) {
        String resolution = fieldText(result, "resolution");
        if (resolution == null || message.contains(resolution)) return message;
        return message + " " + resolution;
    }

    private static String stopText(Object value) {
        if (!(value instanceof String text) || text.isBlank()) return null;
        return text;
    }

    /**
     * A selected stage that will actually run and whose cast row is unresolved.
     * A missing row is drift or an unverified bootstrap stage, not this refusal.
     * A stage the person did not select is left alone.
     */
    private static String unresolvedSelection(Map<String, Object> params, ModelDrift.Result models) {
        Set<String> skipped = new LinkedHashSet<>(models.skipped());
        for (String stage : ModelDrift.selectedStages(params)) {
            if (skipped.contains(stage)) continue;
            Map<String, Object> row = null;
            for (Map<String, Object> candidate : models.cast()) {
                if (stage.equals(String.valueOf(candidate.get("stage")))) {
                    row = candidate;
                    break;
                }
            }
            if (row == null || row.get("unresolved") == null) continue;
            return "stage " + stage + " is selected and its cast row is unresolved: "
                    + row.get("unresolved");
        }
        return null;
    }

    static void deleteDryRun(Path project, String runId) {
        LaunchJobStore.deleteDryRun(project, runId);
    }

    static HumanDecision pending(Path project, String runId) {
        return LaunchJobStore.pending(project, runId);
    }

    String fingerprint(Path project, Path worktree, List<String> argv, Path goal, Set<Path> ignored) {
        return LaunchFingerprinter.fingerprint(home, project, worktree, argv, goal, ignored);
    }

    static String git(Path dir, String... args) {
        return LaunchFingerprinter.git(dir, args);
    }

    static Map<String, Object> lastJson(Path file) {
        return LaunchJobStore.lastJson(file);
    }

    static List<String> tail(Path file, int lines) {
        return LaunchJobStore.tail(file, lines);
    }

    static List<String> redact(List<String> lines) {
        return LaunchJobStore.redact(lines);
    }

    static List<String> display(List<String> argv) {
        return LaunchCommandBuilder.display(argv);
    }

    static Map<String, Object> summaryOf(Job job) {
        return LaunchJobStore.summaryOf(job);
    }

    static Map<String, Object> viewOf(Job job) {
        return LaunchJobStore.viewOf(job);
    }
}
