package dev.oseer.execution.orca;

import dev.oseer.json.Json;
import dev.oseer.testing.Check;
import dev.oseer.testing.FakeOrca;
import dev.oseer.testing.Suite;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Live 2026-12-12: a Codex reviewer on Orca reported worker_done, the release came back
 * dispatch_inactive ("only a settled worker can release") because Orca had not settled the
 * dispatch yet, and the passing review was thrown away as role_orca_lifecycle_unaccounted.
 */
public final class OrcaReleaseSettleTest implements Suite {
    public String name() { return "orca-release-settle"; }

    public void run(Check check) throws Exception {
        AtomicInteger refusals = new AtomicInteger(3);
        AtomicInteger slept = new AtomicInteger();
        OrcaWorkerMonitor monitor = new OrcaWorkerMonitor(client(refusals), millis -> slept.incrementAndGet());
        Map<String, Object> evidence = new LinkedHashMap<>();
        check.that("a release refused while Orca settles is tried again and succeeds",
                monitor.releaseWorker(Path.of("."), "ctx_1", evidence));
        check.eq("after three short waits", 3, slept.get());
        check.eq("which the evidence records", 3, evidence.get("worker_release_waits"));

        AtomicInteger forever = new AtomicInteger(Integer.MAX_VALUE);
        AtomicInteger waited = new AtomicInteger();
        Map<String, Object> stuck = new LinkedHashMap<>();
        check.that("a dispatch that never settles is still reported unreleased",
                !new OrcaWorkerMonitor(client(forever), millis -> waited.incrementAndGet())
                        .releaseWorker(Path.of("."), "ctx_2", stuck));
        check.that("within a bounded wait", waited.get() > 0
                && waited.get() <= OrcaWorkerMonitor.RELEASE_SETTLE_WAIT.toSeconds());
        check.eq("and names Orca's refusal", "dispatch_inactive", stuck.get("worker_release_error_code"));

        AtomicInteger other = new AtomicInteger();
        Map<String, Object> refused = new LinkedHashMap<>();
        OrcaClient denying = new OrcaClient((directory, timeout, args) -> refusal("dispatch_not_found"));
        check.that("another refusal is not waited on",
                !new OrcaWorkerMonitor(denying, millis -> other.incrementAndGet()).releaseWorker(Path.of("."), "ctx_3", refused)
                        && other.get() == 0);

        settleRecorded(check);
    }

    /** A continuation is a new run id: the worker an earlier run left recorded active must not fence it forever. */
    private void settleRecorded(Check check) throws Exception {
        Path root = Files.createTempDirectory("orca-settle-");
        record("run-a", root, "ctx_done");
        record("run-b", root, "ctx_gone");
        record("run-c", root, "ctx_busy");
        List<List<String>> calls = new java.util.concurrent.CopyOnWriteArrayList<>();
        OrcaClient orca = new OrcaClient((directory, timeout, args) -> {
            calls.add(args);
            String dispatch = args.get(args.indexOf("--dispatch") + 1);
            if (args.contains("worker-release")) {
                return FakeOrca.ok(Map.of("dispatchId", dispatch, "state", "already_released"));
            }
            return switch (dispatch) {
                // The shape Orca 1.4 gave live for a settled review worker.
                case "ctx_done" -> FakeOrca.ok(Map.of("dispatch", Map.of("id", dispatch, "taskId", "t",
                        "status", "completed"), "worker", Map.of("dispatchId", dispatch, "state", "succeeded",
                        "stage", "settled"), "terminalResource", Map.of("releaseState", "released")));
                case "ctx_gone" -> refusal(OrcaRecovery.DISPATCH_NOT_FOUND);
                default -> FakeOrca.ok(Map.of("dispatch", Map.of("id", dispatch, "taskId", "t",
                        "status", "dispatched"), "worker", Map.of("dispatchId", dispatch, "state", "running")));
            };
        });
        var closed = OrcaRecovery.settleRecorded(root, orca);
        check.eq("a finished and a forgotten dispatch are closed; a working one is not", 2, closed.size());
        check.eq("the finished one is settled", "settled", new OrcaLifecycle(root, "run-a").read()
                .worker("w").map(worker -> worker.state().jsonValue()).orElse(null));
        check.eq("the one Orca never heard of is stopped", "stopped", new OrcaLifecycle(root, "run-b").read()
                .worker("w").map(worker -> worker.state().jsonValue()).orElse(null));
        check.that("the working one still fences the worktree",
                new OrcaLifecycle(root, "run-c").read().worker("w").map(OrcaLifecycle.Worker::active).orElse(false));
        check.that("only the finished dispatch is released", calls.stream().filter(c -> c.contains("worker-release"))
                .map(c -> c.get(c.indexOf("--dispatch") + 1)).toList().equals(List.of("ctx_done")));
    }

    private static void record(String runId, Path root, String dispatch) throws Exception {
        java.time.Instant now = java.time.Instant.now();
        new OrcaLifecycle(root, runId).mutate(OrcaLifecycle.of(snapshot -> snapshot.withWorker(
                new OrcaLifecycle.Worker("w", "reviewer", "t", dispatch, "term", "sel", "wt", "codex", "m",
                        null, OrcaLifecycle.State.ACTIVE, null, null, now, now))));
    }

    private static OrcaClient client(AtomicInteger refusals) {
        return new OrcaClient((directory, timeout, args) -> {
            if (!args.contains("worker-release")) throw new IllegalStateException("unexpected " + args);
            return refusals.getAndDecrement() > 0 ? refusal("dispatch_inactive")
                    : FakeOrca.ok(Map.of("released", true, "releaseState", "released"));
        });
    }

    private static OrcaClient.Rpc refusal(String code) {
        Map<String, Object> body = Map.of("ok", false, "error", Map.of("code", code));
        return new OrcaClient.Rpc(false, 1, false, 0, body, Map.of(), Json.write(body), "error: " + code);
    }
}
