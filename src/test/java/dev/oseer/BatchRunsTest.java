package dev.oseer;

import dev.oseer.cli.BatchRuns;
import dev.oseer.json.Json;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** {@code oseer batch} (#32): several runs, one shared call ceiling, one joined report. */
public final class BatchRunsTest implements Suite {
    @Override public String name() { return "batch-runs"; }

    @Override public void run(Check check) throws Exception {
        Path sandbox = Files.createTempDirectory("oseer-batch-").toRealPath();
        try {
            Path a = project(sandbox.resolve("wt-a"), 4);
            Path b = project(sandbox.resolve("wt-b"), 4);
            Path c = project(sandbox.resolve("wt-c"), 4);
            Path file = sandbox.resolve("batch.yaml");

            Files.writeString(file, """
                    version: 1
                    parallel: 9
                    colour: blue
                    runs:
                      - project: nowhere
                      - task: hello
                        base_ref: "--upload-pack=x"
                    """);
            check.rejects("every problem in a batch file is reported at once", "parallel: must be 1..4",
                    () -> BatchRuns.parse(file, sandbox));
            check.rejects("an unknown key is refused", "unknown key: colour", () -> BatchRuns.parse(file, sandbox));
            check.rejects("an entry needs a task", "runs[1].task", () -> BatchRuns.parse(file, sandbox));
            check.rejects("an unsafe base ref is refused", "runs[2].base_ref", () -> BatchRuns.parse(file, sandbox));

            // Ceiling 6, each task allows 4, each run spends 1: the third run fits only
            // because the first two gave back what they did not use.
            Files.writeString(file, """
                    version: 1
                    parallel: 2
                    max_role_runs: 6
                    runs:
                      - task: hello
                        project: wt-a
                      - task: hello
                        project: wt-b
                        base_ref: origin/pr-9
                      - task: hello
                        project: wt-c
                        in_place: true
                    """);
            BatchRuns.Batch batch = BatchRuns.parse(file, sandbox);
            check.eq("projects resolve against the batch file", a, batch.entries().get(0).project());
            List<List<String>> calls = Collections.synchronizedList(new ArrayList<>());
            AtomicInteger concurrent = new AtomicInteger();
            AtomicInteger peak = new AtomicInteger();
            Map<String, Object> report = BatchRuns.execute(batch, "b1", sandbox, (directory, argv, stdout, stderr) -> {
                peak.accumulateAndGet(concurrent.incrementAndGet(), Math::max);
                calls.add(argv);
                String runId = argv.get(argv.indexOf("--run-id") + 1);
                Path run = directory.resolve(".oseer/runs").resolve(runId);
                Files.createDirectories(run);
                Files.writeString(run.resolve("task-run.json"), "{\"role_runs\": 1}");
                Files.writeString(stdout, "noise\n" + Json.write(Map.of("ok", true, "reason", "ready_for_human",
                        "next_action", "human_gate", "run_id", runId)));
                Thread.sleep(150);
                concurrent.decrementAndGet();
                return 0;
            });
            List<?> rows = (List<?>) report.get("runs");
            check.eq("every run reached the human gate", true, report.get("ok"));
            check.eq("all three ran under a ceiling smaller than their sum of allowances", 3, calls.size());
            check.eq("the joined report counts the calls actually spent", 3L, report.get("role_runs_used"));
            check.that("no more than parallel runs at once", peak.get() <= 2);
            Map<?, ?> second = (Map<?, ?>) rows.get(1);
            check.eq("each run gets a batch-scoped id", "b1-2", second.get("run_id"));
            check.eq("and its reason", "ready_for_human", second.get("reason"));
            List<String> secondArgv = calls.stream().filter(argv -> argv.contains("b1-2")).findFirst().orElseThrow();
            check.that("base_ref is passed through", secondArgv.containsAll(List.of("--base-ref", "origin/pr-9")));
            check.that("a batch never waits on a human gate", secondArgv.contains("--no-wait-for-gate"));
            List<String> thirdArgv = calls.stream().filter(argv -> argv.contains("b1-3")).findFirst().orElseThrow();
            check.that("in_place is passed through", thirdArgv.contains("--in-place"));
            check.that("the report is written beside the batch",
                    Files.isRegularFile(sandbox.resolve(".oseer/batches/b1/batch.json")));
            check.rejects("a batch id is not reused", "already exists",
                    () -> BatchRuns.execute(batch, "b1", sandbox, (d, argv, out, err) -> 0));

            // A ceiling below one task's allowance: the run is skipped, not started.
            Files.writeString(file, """
                    version: 1
                    max_role_runs: 3
                    runs:
                      - task: hello
                        project: wt-a
                      - task: ghost
                        project: wt-b
                    """);
            AtomicInteger launched = new AtomicInteger();
            Map<String, Object> starved = BatchRuns.execute(BatchRuns.parse(file, sandbox), "b2", sandbox,
                    (d, argv, out, err) -> { launched.incrementAndGet(); return 0; });
            List<?> starvedRows = (List<?>) starved.get("runs");
            check.eq("a run whose allowance does not fit is skipped", "batch_budget_exhausted",
                    ((Map<?, ?>) starvedRows.get(0)).get("reason"));
            check.eq("an unknown task is reported, not run", "task_invalid", ((Map<?, ?>) starvedRows.get(1)).get("reason"));
            check.eq("and nothing was launched", 0, launched.get());
            check.eq("the batch is not ok", false, starved.get("ok"));

            // A run that spends more than it reserved is charged in full (minor 14).
            project(sandbox.resolve("wt-d"), 1);
            Files.writeString(file, """
                    version: 1
                    parallel: 1
                    max_role_runs: 3
                    runs:
                      - task: hello
                        project: wt-d
                      - task: hello
                        project: wt-d
                    """);
            Map<String, Object> overspent = BatchRuns.execute(BatchRuns.parse(file, sandbox), "b3", sandbox,
                    (directory, argv, stdout, stderr) -> {
                        String runId = argv.get(argv.indexOf("--run-id") + 1);
                        Path run = directory.resolve(".oseer/runs").resolve(runId);
                        Files.createDirectories(run);
                        Files.writeString(run.resolve("task-run.json"), "{\"role_runs\": 3}");
                        Files.writeString(stdout, Json.write(Map.of("ok", true, "reason", "ready_for_human")));
                        return 0;
                    });
            List<?> overRows = (List<?>) overspent.get("runs");
            check.eq("spending above the reservation leaves nothing for the next run", "batch_budget_exhausted",
                    ((Map<?, ?>) overRows.get(1)).get("reason"));

            check.eq("--batch-id is read", "b9", BatchRuns.batchIdFrom(new String[] {"batch", "f.yaml", "--batch-id", "b9"}));
            check.rejects("an unknown flag is refused, not ignored", "unknown argument '--dry-run'",
                    () -> BatchRuns.batchIdFrom(new String[] {"batch", "f.yaml", "--dry-run"}));
            check.rejects("a trailing --batch-id needs a value", "--batch-id needs a value",
                    () -> BatchRuns.batchIdFrom(new String[] {"batch", "f.yaml", "--batch-id"}));

            // An interrupted batch stops the runs it started and what they started (major 7).
            Process child = (dev.oseer.core.Platform.isWindows()
                    ? new ProcessBuilder("ping", "-n", "60", "127.0.0.1")
                    : new ProcessBuilder("sh", "-c", "sleep 60 & wait")).start();
            Thread.sleep(300);
            List<ProcessHandle> grandchildren = child.descendants().toList();
            BatchRuns.stopTree(child);
            check.that("the run process is stopped", child.waitFor(10, java.util.concurrent.TimeUnit.SECONDS));
            Thread.sleep(300);
            check.that("and so is everything it started", grandchildren.stream().noneMatch(ProcessHandle::isAlive));

            // Round-3 major 1: an interrupted worker still gives the run its grace period,
            // and keeps its interrupt. The child traps SIGTERM and needs ~1 s to settle; a
            // forced kill would end it with 137 instead of 0.
            if (!dev.oseer.core.Platform.isWindows()) {
                Process settling = new ProcessBuilder("sh", "-c",
                        "trap 'sleep 1; exit 0' TERM; while :; do sleep 0.1; done")
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD).start();
                Thread.sleep(300);
                Thread.currentThread().interrupt();
                long started = System.nanoTime();
                BatchRuns.stopTree(settling);
                long tookMillis = (System.nanoTime() - started) / 1_000_000;
                boolean stillInterrupted = Thread.interrupted(); // also clears it for the rest
                check.that("an interrupted worker keeps its interrupt", stillInterrupted);
                check.that("the run has stopped", !settling.isAlive());
                check.that("it was given time to settle (" + tookMillis + " ms)", tookMillis >= 700);
                check.that("and was not force-killed (exit " + settling.exitValue() + ")",
                        settling.exitValue() != 137);
            }

            // Round-3 minor 3: Ctrl-C during a batch. Once the launcher says it is stopping,
            // the entries that have not started stay queued, and the report says it stopped.
            Files.writeString(file, """
                    version: 1
                    parallel: 1
                    runs:
                      - task: hello
                        project: wt-a
                      - task: hello
                        project: wt-b
                      - task: hello
                        project: wt-c
                    """);
            java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
            AtomicInteger started = new AtomicInteger();
            Map<String, Object> halted = BatchRuns.execute(BatchRuns.parse(file, sandbox), "b-stop", sandbox,
                    new BatchRuns.Launcher() {
                        @Override
                        public int launch(Path directory, List<String> argv, Path stdout, Path stderr) {
                            started.incrementAndGet();
                            stop.set(true); // Ctrl-C arrives while the first run is going
                            return 130;
                        }

                        @Override
                        public boolean stopping() { return stop.get(); }
                    });
            List<?> haltedRows = (List<?>) halted.get("runs");
            check.eq("only the run already going was started", 1, started.get());
            check.eq("the rest stay queued", List.of("queued", "queued"), List.of(
                    ((Map<?, ?>) haltedRows.get(1)).get("state"), ((Map<?, ?>) haltedRows.get(2)).get("state")));
            check.that("and are not reported as launch failures",
                    haltedRows.stream().noneMatch(row -> "launch_failed".equals(((Map<?, ?>) row).get("reason"))));
            check.eq("the report says the batch stopped", Boolean.TRUE, halted.get("stopped"));
            check.eq("and is not ok", false, halted.get("ok"));
            check.contains("batch.json on disk agrees", Files.readString(
                    sandbox.resolve(".oseer/batches/b-stop/batch.json")), "\"stopped\"");

            // Review m8b/m9d: a submitted run refused at the door (the hook set `stopping`
            // between the loop's check and the launch) goes back to queued, with no log and
            // no reservation left behind.
            Files.writeString(file, """
                    version: 1
                    parallel: 1
                    max_role_runs: 50
                    runs:
                      - task: hello
                        project: wt-a
                      - task: hello
                        project: wt-b
                    """);
            java.util.concurrent.atomic.AtomicBoolean door = new java.util.concurrent.atomic.AtomicBoolean();
            Map<String, Object> refused = BatchRuns.execute(BatchRuns.parse(file, sandbox), "b-door", sandbox,
                    new BatchRuns.Launcher() {
                        @Override
                        public int launch(Path directory, List<String> argv, Path stdout, Path stderr) throws Exception {
                            door.set(true);
                            throw new BatchRuns.BatchStopping();
                        }

                        @Override
                        public boolean stopping() { return door.get(); }
                    });
            Map<?, ?> first = (Map<?, ?>) ((List<?>) refused.get("runs")).get(0);
            check.eq("a run refused at the door is queued again", "queued", first.get("state"));
            check.eq("with the reason", "batch_stopping", first.get("reason"));
            check.that("and no log path for a file that was never written", !first.containsKey("log"));
            check.that("and no reservation", !first.containsKey("reserved_role_runs"));
            check.eq("the next entry was not started", "queued",
                    ((Map<?, ?>) ((List<?>) refused.get("runs")).get(1)).get("state"));
            check.eq("the report says it stopped", Boolean.TRUE, refused.get("stopped"));

            // The real launcher's refusal and hook lifecycle: suite `batch-launcher`.

            // Round-2 minor 6: the batch folder is excluded in the repository it is started
            // from, even when no entry runs there (here none runs at all).
            Path home = sandbox.resolve("home-repo");
            Files.createDirectories(home.resolve(".git/info"));
            Files.writeString(file, """
                    version: 1
                    runs:
                      - task: missing-task
                        project: wt-a
                    """);
            Map<String, Object> skipped = BatchRuns.execute(BatchRuns.parse(file, sandbox), "b-excl", home,
                    (directory, argv, stdout, stderr) -> { throw new AssertionError("nothing should start"); });
            check.eq("the entry is skipped", false, skipped.get("ok"));
            check.contains("and the batch folder is excluded where the batch started",
                    Files.readString(home.resolve(".git/info/exclude")), "/.oseer/batches/");
        } finally {
            try (var walk = Files.walk(sandbox)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
            }
        }
    }

    private static Path project(Path root, int calls) throws Exception {
        Files.createDirectories(root.resolve(".oseer/tasks"));
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve(".oseer/project.yaml"), """
                version: 1
                project: batch
                base_ref: HEAD
                checks: { fast: [check] }
                scopes: { code: [src] }
                """);
        Files.writeString(root.resolve(".oseer/tasks/hello.yaml"), """
                version: 1
                id: hello
                goal: Toggle the greeting
                risk: low
                scope: [src]
                acceptance: [check]
                budgets: { max_role_runs: %d }
                """.formatted(calls));
        return root;
    }
}
