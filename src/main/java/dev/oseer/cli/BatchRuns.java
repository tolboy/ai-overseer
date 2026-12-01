package dev.oseer.cli;

import dev.oseer.config.ConfigLoader;
import dev.oseer.json.Json;
import dev.oseer.yaml.Yaml;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * {@code oseer batch <file.yaml>} (#32): several task runs, each in its own project or
 * worktree, optionally in parallel, under one shared call ceiling, with one joined report.
 *
 * <p>Each entry is an ordinary {@code oseer run} subprocess, so isolation, leases, gates and
 * the human gate are exactly what a single run does; nothing here reaches into the engine.
 * The shared ceiling is enforced by admission: before an entry starts, its task's own
 * {@code max_role_runs} is reserved from the batch's remaining calls, and when it finishes the
 * calls it did not use ({@code role_runs} in its summary) are returned. A run can never spend
 * more than its task allows, so the batch can never spend more than its ceiling. An entry
 * whose reservation does not fit waits for a running entry to return calls, and is skipped
 * with {@code batch_budget_exhausted} when nothing is left to wait for.</p>
 *
 * <pre>
 * version: 1
 * parallel: 2              # 1..4, default 1
 * max_role_runs: 12        # shared ceiling, optional
 * runs:
 *   - task: review-pr-8    # a task id or YAML path, as for oseer run
 *     project: ../wt-pr8   # optional, relative to this file; default: the current directory
 *     base_ref: origin/pr-8  # optional, passed as --base-ref
 *     in_place: false      # optional, passed as --in-place
 * </pre>
 */
public final class BatchRuns {
    public static final int MAX_RUNS = 20;
    public static final int MAX_PARALLEL = 4;
    private static final Set<String> TOP_KEYS = Set.of("version", "parallel", "max_role_runs", "runs");
    private static final Set<String> ENTRY_KEYS = Set.of("task", "project", "base_ref", "in_place");
    private static final Pattern BATCH_ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,39}");
    private static final Pattern SAFE_REF = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._/@-]{0,199}");

    /** Starts one {@code oseer} subprocess and returns its exit code. */
    public interface Launcher {
        int launch(Path directory, List<String> argv, Path stdout, Path stderr) throws Exception;

        /** True once the batch is being stopped (Ctrl-C): queued entries are left queued. */
        default boolean stopping() { return false; }

        /** Called once the batch has written its final report, stopped or not. */
        default void reported() {}
    }

    public record Entry(int index, String task, Path project, String baseRef, boolean inPlace) {}

    public record Batch(int parallel, Long maxRoleRuns, List<Entry> entries) {}

    private BatchRuns() {}

    /** Reads and validates a batch file; every problem is reported at once. */
    public static Batch parse(Path file, Path cwd) throws IOException {
        Map<String, Object> root = Yaml.parseMapping(Files.readString(file, StandardCharsets.UTF_8));
        List<String> problems = new ArrayList<>();
        for (String key : root.keySet()) if (!TOP_KEYS.contains(key)) problems.add("unknown key: " + key);
        if (!Long.valueOf(1).equals(asLong(root.get("version")))) problems.add("version: must be 1");
        Long parallel = root.containsKey("parallel") ? asLong(root.get("parallel")) : Long.valueOf(1);
        if (parallel == null || parallel < 1 || parallel > MAX_PARALLEL) {
            problems.add("parallel: must be 1.." + MAX_PARALLEL);
            parallel = 1L;
        }
        Long ceiling = null;
        if (root.containsKey("max_role_runs")) {
            ceiling = asLong(root.get("max_role_runs"));
            if (ceiling == null || ceiling < 1 || ceiling > 50L * MAX_RUNS) {
                problems.add("max_role_runs: must be 1.." + 50 * MAX_RUNS);
                ceiling = null;
            }
        }
        List<Entry> entries = new ArrayList<>();
        Object runs = root.get("runs");
        if (!(runs instanceof List<?> list) || list.isEmpty()) {
            problems.add("runs: must list at least one run");
        } else if (list.size() > MAX_RUNS) {
            problems.add("runs: at most " + MAX_RUNS + " runs");
        } else {
            Path base = file.toAbsolutePath().normalize().getParent();
            for (int i = 0; i < list.size(); i++) {
                String where = "runs[" + (i + 1) + "]";
                if (!(list.get(i) instanceof Map<?, ?> raw)) {
                    problems.add(where + ": must be a mapping with task");
                    continue;
                }
                for (Object key : raw.keySet()) {
                    if (!ENTRY_KEYS.contains(String.valueOf(key))) problems.add(where + ": unknown key " + key);
                }
                String task = raw.get("task") instanceof String text ? text.strip() : "";
                if (task.isEmpty() || task.length() > 200 || task.startsWith("-")) {
                    problems.add(where + ".task: name a task id or YAML path");
                }
                Path project = cwd.toAbsolutePath().normalize();
                if (raw.get("project") != null) {
                    if (raw.get("project") instanceof String text && !text.isBlank() && !text.startsWith("-")) {
                        project = base.resolve(text.strip()).normalize();
                        if (!Files.isDirectory(project)) problems.add(where + ".project: not a directory: " + project);
                    } else {
                        problems.add(where + ".project: must be a directory path");
                    }
                }
                String baseRef = null;
                if (raw.get("base_ref") != null) {
                    if (raw.get("base_ref") instanceof String text && SAFE_REF.matcher(text).matches()
                            && !text.contains("..")) {
                        baseRef = text;
                    } else {
                        problems.add(where + ".base_ref: not a safe git revision name");
                    }
                }
                Object inPlace = raw.get("in_place");
                if (inPlace != null && !(inPlace instanceof Boolean)) problems.add(where + ".in_place: must be true or false");
                entries.add(new Entry(i + 1, task, project, baseRef, Boolean.TRUE.equals(inPlace)));
            }
        }
        if (!problems.isEmpty()) {
            throw new IllegalArgumentException("batch file " + file + " is invalid:\n  " + String.join("\n  ", problems));
        }
        return new Batch(parallel.intValue(), ceiling, entries);
    }

    /** The CLI entry: {@code oseer batch <file> [--batch-id ID]}. */
    static int run(String[] args) throws Exception {
        if (args.length < 2 || args[1].startsWith("-")) {
            throw new IllegalArgumentException("batch requires a batch YAML file (see oseer help)");
        }
        String batchId = batchIdFrom(args);
        Path cwd = Path.of(".").toAbsolutePath().normalize();
        Map<String, Object> report;
        // The Ctrl-C hook lives as long as this batch, not as long as the JVM.
        try (ProcessLauncher launcher = processLauncher()) {
            report = execute(parse(Path.of(args[1]), cwd), batchId, cwd, launcher);
        }
        CliOutput.json(report);
        return Boolean.TRUE.equals(report.get("ok")) ? 0 : 1;
    }

    /** The batch id from {@code --batch-id}, refusing anything else so a typo is not ignored. */
    public static String batchIdFrom(String[] args) {
        String batchId = defaultBatchId();
        for (int index = 2; index < args.length; index++) {
            if (args[index].equals("--batch-id")) {
                if (index + 1 >= args.length || args[index + 1].startsWith("-")) {
                    throw new IllegalArgumentException("--batch-id needs a value");
                }
                batchId = args[++index];
            } else {
                throw new IllegalArgumentException("batch: unknown argument '" + args[index] + "'");
            }
        }
        return batchId;
    }

    static String defaultBatchId() {
        return "batch-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
    }

    /**
     * Runs the batch. The joined report is also written to
     * {@code <cwd>/.oseer/batches/<batch-id>/batch.json}, rewritten as each entry starts and ends
     * so a person (or the dashboard) can read where the batch is.
     */
    public static Map<String, Object> execute(Batch batch, String batchId, Path cwd, Launcher launcher)
            throws Exception {
        try {
            return executeBatch(batch, batchId, cwd, launcher);
        } finally {
            // The Ctrl-C hook waits for this, briefly, so the final batch.json (with
            // `stopped: true`) reaches disk before the JVM halts.
            launcher.reported();
        }
    }

    private static Map<String, Object> executeBatch(Batch batch, String batchId, Path cwd, Launcher launcher)
            throws Exception {
        if (!BATCH_ID.matcher(batchId).matches()) {
            throw new IllegalArgumentException("--batch-id must be lowercase letters, digits and dashes, up to 40");
        }
        Path folder = cwd.resolve(".oseer/batches").resolve(batchId);
        if (Files.exists(folder)) throw new IllegalArgumentException("batch " + batchId + " already exists: " + folder);
        // The batch folder is runtime output wherever the batch is started from, even when
        // no entry runs in this repository (or none runs at all).
        dev.oseer.git.RunsExclusion.ensure(cwd);
        Files.createDirectories(folder);
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("batch_id", batchId);
        report.put("parallel", (long) batch.parallel());
        report.put("max_role_runs", batch.maxRoleRuns());
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Entry entry : batch.entries()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("index", (long) entry.index());
            row.put("task", entry.task());
            row.put("project", entry.project().toString());
            row.put("run_id", batchId + "-" + entry.index());
            row.put("state", "queued");
            rows.add(row);
        }
        report.put("runs", rows);
        Path reportFile = folder.resolve("batch.json");
        long[] remaining = {batch.maxRoleRuns() == null ? Long.MAX_VALUE : batch.maxRoleRuns()};
        ExecutorService pool = Executors.newFixedThreadPool(batch.parallel());
        CompletionService<Integer> done = new ExecutorCompletionService<>(pool);
        int inFlight = 0;
        try {
            synchronized (report) { write(reportFile, report); }
            for (Entry entry : batch.entries()) {
                // Stopping: what has not started stays `queued` in batch.json rather than
                // being walked through `running` to `launch_failed` while the JVM halts.
                if (launcher.stopping()) break;
                Map<String, Object> row = rows.get(entry.index() - 1);
                long reserve;
                try {
                    reserve = new ConfigLoader().load(entry.project(), entry.task()).resolved().budget().maxRoleRuns();
                } catch (Exception invalid) {
                    settle(report, reportFile, row, "task_invalid", String.valueOf(invalid.getMessage()));
                    continue;
                }
                while (inFlight > 0 && (inFlight >= batch.parallel() || reserve > remaining[0])) {
                    refund(remaining, rows.get(done.take().get() - 1));
                    inFlight--;
                }
                if (launcher.stopping()) break;
                if (reserve > remaining[0]) {
                    synchronized (report) { row.put("reserved_role_runs", reserve); }
                    settle(report, reportFile, row, "batch_budget_exhausted",
                            "the task allows " + reserve + " calls; the batch has " + remaining[0] + " left");
                    continue;
                }
                remaining[0] -= reserve;
                synchronized (report) {
                    row.put("reserved_role_runs", reserve);
                    row.put("state", "running");
                    row.put("log", folder.resolve(entry.index() + ".log").toString());
                    write(reportFile, report);
                }
                done.submit(() -> {
                    // Built off to the side and applied under the lock: another thread may be
                    // serialising the report while this run is still going.
                    Map<String, Object> result = runOne(entry, String.valueOf(row.get("run_id")), folder, launcher);
                    synchronized (report) {
                        if ("batch_stopping".equals(result.get("reason"))) {
                            // Refused at the door: it never ran, so it has no log and holds no
                            // reservation (the batch is stopping; nothing more is launched).
                            row.remove("log");
                            row.remove("reserved_role_runs");
                        }
                        row.putAll(result);
                        write(reportFile, report);
                    }
                    return entry.index();
                });
                inFlight++;
            }
            while (inFlight > 0) {
                refund(remaining, rows.get(done.take().get() - 1));
                inFlight--;
            }
        } finally {
            // An interrupt (Ctrl-C) or a failed entry ends the batch: the launcher stops each
            // in-flight run's process tree when its thread is interrupted, so nothing keeps
            // spending after the batch has returned.
            pool.shutdownNow();
            if (!pool.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS)) {
                System.err.println("batch: some runs did not stop within 30 seconds");
            }
        }
        long used = 0;
        boolean ok = true;
        for (Map<String, Object> row : rows) {
            if (row.get("role_runs") instanceof Long calls) used += calls;
            ok &= "ready_for_human".equals(row.get("reason"));
        }
        report.put("role_runs_used", used);
        if (launcher.stopping()) report.put("stopped", true);
        report.put("ok", ok);
        report.put("report_path", reportFile.toString());
        synchronized (report) { write(reportFile, report); }
        return report;
    }

    private static void refund(long[] remaining, Map<String, Object> row) {
        if (remaining[0] == Long.MAX_VALUE) return;
        long reserved = row.get("reserved_role_runs") instanceof Long value ? value : 0;
        // Charge what the run actually spent, even above its reservation (a worktree's own
        // task file can allow more than the project's copy did).
        long used = row.get("role_runs") instanceof Long value ? value : reserved;
        remaining[0] = Math.max(0L, remaining[0] + reserved - used);
    }

    private static void settle(Map<String, Object> report, Path file, Map<String, Object> row,
                               String reason, String message) throws IOException {
        synchronized (report) {
            row.put("state", "skipped");
            row.put("ok", false);
            row.put("reason", reason);
            row.put("message", message);
            write(file, report);
        }
    }

    private static Map<String, Object> runOne(Entry entry, String runId, Path folder, Launcher launcher) {
        Map<String, Object> row = new LinkedHashMap<>();
        List<String> argv = new ArrayList<>(List.of("run", entry.task(), "--run-id", runId,
                "--no-wait-for-gate", "--no-decision-page", "--no-workspace-status", "--no-orca-gate"));
        if (entry.baseRef() != null) argv.addAll(List.of("--base-ref", entry.baseRef()));
        if (entry.inPlace()) argv.add("--in-place");
        Path stdout = folder.resolve(entry.index() + ".out.json");
        Path stderr = folder.resolve(entry.index() + ".log");
        int exit;
        try {
            exit = launcher.launch(entry.project(), argv, stdout, stderr);
        } catch (Exception failed) {
            if (launcher.stopping() && failed instanceof BatchStopping) {
                // Refused at the door while the batch stops: it never started.
                row.put("state", "queued");
                row.put("reason", "batch_stopping");
                return row;
            }
            row.put("state", "finished");
            row.put("ok", false);
            row.put("reason", "launch_failed");
            row.put("message", String.valueOf(failed.getMessage()));
            return row;
        }
        row.put("exit", (long) exit);
        row.put("state", "finished");
        Map<String, Object> result = null;
        try {
            if (Files.isRegularFile(stdout)) result = Json.findLastObject(Files.readString(stdout, StandardCharsets.UTF_8));
        } catch (Exception unreadable) {
            result = null;
        }
        if (result == null) {
            row.put("ok", false);
            row.put("reason", "run_report_missing");
            return row;
        }
        for (String key : List.of("ok", "reason", "next_action", "worktree", "report_path")) {
            if (result.get(key) != null) row.put(key, result.get(key));
        }
        Path where = result.get("worktree") instanceof String tree ? Path.of(tree) : entry.project();
        Path summary = where.resolve(".oseer/runs").resolve(runId).resolve("task-run.json");
        try {
            if (Files.isRegularFile(summary)
                    && Json.parseObject(Files.readString(summary, StandardCharsets.UTF_8)).get("role_runs") instanceof Number calls) {
                row.put("role_runs", calls.longValue());
            }
        } catch (Exception unreadable) {
            // Without a summary the whole reservation stays charged: the conservative reading.
        }
        return row;
    }

    /**
     * The report is read live while runs start and end, so it goes through the same
     * replace-with-retry as every other JSON file: on Windows a reader without delete sharing
     * (or a virus scanner) briefly blocks the rename.
     */
    private static void write(Path file, Map<String, Object> report) throws IOException {
        dev.oseer.json.JsonFile.writeAtomically(file, report);
    }

    private static Long asLong(Object value) {
        if (value instanceof Long number) return number;
        if (value instanceof Integer number) return number.longValue();
        if (value instanceof String text && text.matches("\\d{1,6}")) return Long.parseLong(text);
        return null;
    }

    /** A launch refused because the batch is stopping. */
    public static final class BatchStopping extends IllegalStateException {
        public BatchStopping() { super("the batch is stopping; not started"); }
    }

    /** This process's own Java and class path, the same way the dashboard launches runs. */
    static ProcessLauncher processLauncher() {
        return new ProcessLauncher();
    }

    /**
     * Starts each run as a child {@code oseer run} and stops them all on Ctrl-C.
     *
     * <p>Ctrl-C does not interrupt worker threads; it runs shutdown hooks. Every run still in
     * flight is stopped there too, or it outlives the batch and keeps spending. Starting a run
     * and the hook's sweep take the same lock, and the hook first sets {@link #stopping()}: a
     * run queued while the hook is killing the others is refused instead of started after the
     * sweep and orphaned, and {@link #execute} stops walking the entries. The hook is removed
     * by {@link #close()}, so it is scoped to one batch (round-3 follow-up to #67).</p>
     */
    static final class ProcessLauncher implements Launcher, AutoCloseable {
        private final Set<Process> live = new java.util.HashSet<>();
        private final java.util.concurrent.atomic.AtomicBoolean stopping = new java.util.concurrent.atomic.AtomicBoolean();
        private final Thread hook = new Thread(this::stopAll, "oseer-batch-stop");
        private final java.util.concurrent.CountDownLatch reported = new java.util.concurrent.CountDownLatch(1);
        private final List<String> command = List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                String.join(File.pathSeparator, Stream.of(System.getProperty("java.class.path")
                                .split(Pattern.quote(File.pathSeparator), -1))
                        .map(entry -> Path.of(entry).toAbsolutePath().normalize().toString()).toList()),
                "dev.oseer.Main");

        ProcessLauncher() {
            Runtime.getRuntime().addShutdownHook(hook);
        }

        @Override
        public boolean stopping() { return stopping.get(); }

        /** What the Ctrl-C hook runs: refuse new launches, then stop every live tree. */
        void stopAll() {
            List<Process> sweep;
            synchronized (live) {
                stopping.set(true);
                sweep = List.copyOf(live);
            }
            // Every tree is signalled first, then waited for together, so N runs take one
            // grace period, not N of them.
            List<ProcessHandle> all = new ArrayList<>();
            for (Process process : sweep) {
                all.addAll(process.descendants().toList());
                all.add(process.toHandle());
            }
            all.forEach(ProcessHandle::destroy);
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(STOP_GRACE_SECONDS);
            for (ProcessHandle handle : all) {
                long left = deadline - System.nanoTime();
                try {
                    if (left > 0) handle.onExit().get(left, java.util.concurrent.TimeUnit.NANOSECONDS);
                } catch (Exception notYet) {
                    // forced below
                }
            }
            all.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
            // On a real Ctrl-C the JVM halts as soon as this hook returns. Give the batch a
            // moment to wake up and write its final batch.json, `stopped: true` included.
            try {
                reported.await(REPORT_GRACE_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException halting) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public void reported() { reported.countDown(); }

        @Override
        public int launch(Path directory, List<String> argv, Path stdout, Path stderr) throws Exception {
            List<String> full = new ArrayList<>(command);
            full.addAll(argv);
            Process process;
            synchronized (live) {
                if (stopping.get()) throw new BatchStopping();
                process = new ProcessBuilder(full).directory(directory.toFile())
                        .redirectOutput(stdout.toFile()).redirectError(stderr.toFile()).start();
                live.add(process);
            }
            boolean finished = false;
            try {
                process.getOutputStream().close();
                int exit = process.waitFor();
                finished = true;
                return exit;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw interrupted;
            } finally {
                // Anything but a normal exit (an interrupt, a failed stdin close) stops the run.
                if (!finished && process.isAlive()) stopTree(process);
                synchronized (live) { live.remove(process); }
            }
        }

        @Override
        public void close() {
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException alreadyShuttingDown) {
                // The hook is running or has run; nothing to remove.
            }
        }
    }

    /** How long a stopped run gets to settle (record the interrupt, release its lease). */
    static final long STOP_GRACE_SECONDS = 5;

    /** How long the Ctrl-C hook waits for the batch to write its final report. */
    static final long REPORT_GRACE_MILLIS = 2_000;

    /**
     * Stops a run and everything it started: vendor CLIs, browsers, gate commands.
     *
     * <p>Usually called from a worker thread that was just interrupted (Ctrl-C, a failed
     * entry ending the batch). Waiting on an interrupted thread throws at once, which used to
     * kill the run with no grace at all, so its {@code oseer run} never recorded
     * {@code controller_interrupted} or settled its worktree lease, and the catch then
     * cleared the flag the caller had just set. The flag is now set aside for the wait and
     * restored afterwards, and the wait runs to its deadline (round-3 follow-up to #67).</p>
     */
    public static void stopTree(Process process) {
        boolean interrupted = Thread.interrupted();
        try {
            List<ProcessHandle> children = process.descendants().toList();
            process.destroy();
            children.forEach(ProcessHandle::destroy);
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(STOP_GRACE_SECONDS);
            while (process.isAlive()) {
                long left = deadline - System.nanoTime();
                if (left <= 0) break;
                try {
                    process.waitFor(left, java.util.concurrent.TimeUnit.NANOSECONDS);
                } catch (InterruptedException again) {
                    interrupted = true; // remembered; the grace period still runs out
                }
            }
            if (process.isAlive()) process.destroyForcibly();
            children.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
