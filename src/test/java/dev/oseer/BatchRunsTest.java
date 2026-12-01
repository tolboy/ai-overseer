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
