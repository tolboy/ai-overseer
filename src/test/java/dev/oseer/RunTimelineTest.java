package dev.oseer;

import dev.oseer.dashboard.Dashboard;
import dev.oseer.dashboard.RunTimeline;
import dev.oseer.json.Json;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The run timeline projection, its evidence route and the dashboard frame that shows them. */
public final class RunTimelineTest implements Suite {
    public String name() { return "run-timeline"; }

    public void run(Check check) throws Exception {
        // The headline names what went wrong, attempt by attempt, not only the run's reason.
        var failedStep = new java.util.LinkedHashMap<String, Object>();
        failedStep.put("stage", "review"); failedStep.put("status", "failed"); failedStep.put("profile", "fallback");
        failedStep.put("code", "role_api_output_truncated");
        failedStep.put("failed_attempts", java.util.List.of(
                java.util.Map.of("profile", "primary", "http_status", 502L, "code", "role_api_provider_error"),
                java.util.Map.of("profile", "fallback", "http_status", 200L, "code", "role_api_output_truncated")));
        var causes = dev.oseer.dashboard.RunTimeline.stopCauses(java.util.List.of(
                new java.util.LinkedHashMap<>(java.util.Map.of("stage", "implement", "status", "passed")), failedStep));
        check.eq("both attempts are causes, the last one once", 2, causes.size());
        check.eq("the first cause carries its HTTP status", 502L, causes.get(0).get("http_status"));
        check.eq("the last cause is the truncation", "role_api_output_truncated", causes.get(1).get("code"));
        check.eq("no failed step, no causes", 0, dev.oseer.dashboard.RunTimeline.stopCauses(java.util.List.of()).size());
        Path root = Files.createTempDirectory("oseer-run-timeline-");
        Path runs = root.resolve(".oseer/runs");
        String id = "run-alpha";
        Files.createDirectories(runs.resolve(id));
        Files.writeString(runs.resolve(id + "/run.json"), Json.write(Map.of("run_id", id, "task_id", "demo",
                "reserved_at", "2026-11-16T10:00:00Z")));
        Path baselineDir = Files.createDirectories(runs.resolve(id + "--baseline-0"));
        Files.writeString(baselineDir.resolve("baseline-gate.json"), Json.write(Map.of("phase", "baseline", "ok", true,
                "commands", List.of(command("make test", 0, 1200)))));
        Path implementer = Files.createDirectories(runs.resolve(id + "--implementer-0"));
        Files.createDirectories(implementer.resolve("prompts"));
        Files.createDirectories(implementer.resolve("raw"));
        Files.createDirectories(implementer.resolve("artifacts"));
        Files.writeString(implementer.resolve("prompts/implementer.md"), "Do the task");
        Files.writeString(implementer.resolve("raw/implementer.stdout.txt"),
                "working\nkey sk-proj-ABCDEFGHIJKLMNOPQRSTUVWX01 used\nAuthorization: Bearer abcdefghijklmnop12345\napi_key=\"hunter2hunter2\"\ndone");
        Files.writeString(implementer.resolve("raw/unfinished.stderr.txt"),
                "before\n-----BEGIN PRIVATE KEY-----\nUNFINISHED_KEY_BODY\n");
        Files.writeString(implementer.resolve("artifacts/implementer.json"), "{\"status\":\"done\"}");
        Files.writeString(implementer.resolve("view-implementer.json"), "{\"command\":\"secret argv\"}");
        Files.writeString(implementer.resolve("evidence.jsonl"), "{}\n");
        Path gates = Files.createDirectories(runs.resolve(id + "--gates-0"));
        Files.writeString(gates.resolve("machine-gate.json"), Json.write(Map.of("phase", "acceptance", "ok", false,
                "violations", List.of(), "changed_paths", List.of("a", "b"),
                "commands", List.of(command("make test", 2, 900), command("api_key=gate-credential-value make lint", 1, 300), command("make build", 0, 500)))));
        Path reproduce = Files.createDirectories(runs.resolve(id + "--reproduction-0"));
        Files.writeString(reproduce.resolve("reproduction-gate.json"), Json.write(Map.of("phase", "reproduction",
                "ok", true, "commands", List.of(command("make repro", 1, 50)))));
        Path look = Files.createDirectories(runs.resolve(id + "--visual-qa-0/screenshots"));
        Files.write(look.resolve("800x600.png"), new byte[] {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 0, 0});
        Files.writeString(look.resolve("fake.png"), "not an image at all");
        Files.write(look.resolve("bad-signature.png"), new byte[] {(byte) 0x89, 'P', 'N', 'G', 0, 0, 0, 0});

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("run_id", id); summary.put("task_id", "demo"); summary.put("ok", false);
        summary.put("reason", "gates_failed"); summary.put("total_cost_usd", 0.5); summary.put("unpriced_calls", 1L);
        summary.put("safe_next_step", "Preserve {{t:shell.passed}} here");
        summary.put("baseline_required", true); summary.put("baseline_ok", true); summary.put("baseline_code", "passed");
        summary.put("baseline_commands", List.of("make test"));
        summary.put("baseline_report", root.resolve(".oseer/runs/" + id + "--baseline-0/baseline-gate.json").toString());
        summary.put("decision_note", "PRIVATE_NOTE_MARKER");
        summary.put("unverified_findings", List.of(Map.of(
                "id", "made-up-line", "stage", "review", "path", "src/missing.java",
                "severity", "P2", "severity_as_filed", "P1",
                "verification_reason", "file_missing",
                "verification_detail", "src/missing.java is not in the reviewed tree")));
        summary.put("finding_history", List.of(Map.of("stage", "review", "findings", List.of(
                Map.of("id", "contract acceptance / case 1", "category", "contract_gap", "severity", "P1", "status", "open", "message", "FINDING_PROSE"),
                Map.of("id", "closed", "category", "contract_gap", "severity", "P1", "status", "closed"),
                Map.of("id", "defect", "category", "product_defect", "severity", "P1", "status", "open")))));
        summary.put("workflow", List.of(Map.of("stage", "implement", "run", "role", "role", "implementer", "when", List.of()),
                Map.of("stage", "gates", "run", "machine_gates", "when", List.of()),
                Map.of("stage", "review", "run", "role", "role", "reviewer", "when", List.of("review_required")),
                Map.of("stage", "review-second", "run", "role", "role", "reviewer", "when", List.of()),
                Map.of("stage", "look", "run", "role", "role", "reviewer", "when", List.of())));
        summary.put("completed_stages", List.of("implement"));
        summary.put("pending_stages", List.of(Map.of("stage", "gates", "reason", "did_not_pass"),
                Map.of("stage", "review-second", "reason", "not_reached"),
                Map.of("stage", "look", "reason", "judged_an_earlier_candidate")));
        summary.put("inapplicable_stages", List.of("review"));
        Map<String, Object> attempt1 = new LinkedHashMap<>();
        attempt1.put("duration_millis", 1000L); attempt1.put("model_requested", "m-1"); attempt1.put("model_reported", null);
        attempt1.put("effort_requested", "high"); attempt1.put("runner", "direct"); attempt1.put("raw_stdout", "SECRET_RAW_MARKER");
        Map<String, Object> attempt2 = new LinkedHashMap<>(attempt1);
        attempt2.put("duration_millis", 2500L); attempt2.put("model_reported", "m-1-build");
        attempt2.put("tokens", Map.of("input", 10L, "output", 20L, "cache", 99L));
        Map<String, Object> pricedAttempt = new LinkedHashMap<>(attempt2);
        pricedAttempt.put("duration_millis", 500L);
        pricedAttempt.put("cost_usd", 0.25);
        Map<String, Object> billed = new LinkedHashMap<>();
        billed.put("ok", false);
        billed.put("code", "role_api_timeout");
        billed.put("may_be_billed", true);
        billed.put("profile", "writer");
        billed.put("duration_millis", 100L);
        Map<String, Object> roleStep = new LinkedHashMap<>();
        roleStep.put("step", "implementer"); roleStep.put("stage", "implement"); roleStep.put("attempt", 0L);
        roleStep.put("ok", true); roleStep.put("code", "ok"); roleStep.put("profile", "writer"); roleStep.put("vendor", "acme");
        roleStep.put("cost_usd", 0.25); roleStep.put("vendor_attempts", List.of(pricedAttempt, attempt1, billed, attempt2));
        roleStep.put("artifact_path", ".oseer/runs/" + id + "--implementer-0/artifacts/implementer.json");
        summary.put("steps", List.of(
                Map.of("step", "baseline", "attempt", 0L, "ok", true, "code", "passed",
                        "report", root.resolve(".oseer/runs/" + id + "--baseline-0/baseline-gate.json").toString()),
                Map.of("step", "reproduction", "attempt", 0L, "ok", true, "code", "passed",
                        "report", reproduce.resolve("reproduction-gate.json").toString()),
                roleStep,
                Map.of("step", "gates", "stage", "gates", "attempt", 0L, "ok", false, "code", "gates_failed",
                        "report", root.resolve(".oseer/runs/" + id + "--gates-0/machine-gate.json").toString()),
                Map.of("step", "visual_qa", "stage", "browser", "attempt", 0L, "ok", true, "code", "passed",
                        "report", root.resolve(".oseer/runs/" + id + "--visual-qa-0/visual-qa.json").toString())));
        Files.writeString(runs.resolve(id + "/task-run.json"), Json.write(summary));

        Map<String, Object> timeline = RunTimeline.read(root, id);
        check.eq("a summarised run is finished", "finished", timeline.get("state"));
        // L26: the gate's summary exists while the question is still open.
        Path decisionFile = runs.resolve(id + "/decision.json");
        Files.writeString(decisionFile, Json.write(Map.of("state", "pending", "kind", "success",
                "options", List.of("accept", "reject"))));
        check.eq("a run whose decision is pending is not reported as finished", "awaiting_decision",
                RunTimeline.read(root, id).get("state"));
        Files.writeString(decisionFile, Json.write(Map.of("state", "resolved", "kind", "success",
                "decision", "accept")));
        check.eq("once decided it is finished", "finished", RunTimeline.read(root, id).get("state"));
        Files.delete(decisionFile);
        check.eq("task identity is read", "demo", timeline.get("task_id"));
        List<?> steps = (List<?>) timeline.get("steps");
        check.eq("every summary step is on the timeline", 5, steps.size());
        Map<?, ?> baselineStep = (Map<?, ?>) steps.get(0), role = (Map<?, ?>) steps.get(2), gate = (Map<?, ?>) steps.get(3);
        check.eq("baseline is a gate", "gate", baselineStep.get("kind"));
        check.eq("baseline duration comes from its commands", 1200L, ((Number) baselineStep.get("duration_ms")).longValue());
        check.eq("role duration sums every vendor attempt", 4100L, ((Number) role.get("duration_ms")).longValue());
        check.eq("summary labels the role", "implementer", role.get("role"));
        check.eq("model is the one the last attempt reported", "m-1-build", role.get("model"));
        check.eq("requested model is kept beside it", "m-1", role.get("model_requested"));
        check.eq("effort is the requested effort", "high", role.get("effort"));
        check.eq("attempt count is shown", 4, ((Number) role.get("vendor_attempts")).intValue());
        check.eq("unpriced calls are counted per vendor attempt", 3L, ((Number) role.get("unpriced_calls")).longValue());
        check.eq("a vendor call without a price is unpriced, not free", true, role.get("unpriced"));
        check.eq("only input and output tokens are shown", Map.of("input", 10L, "output", 20L), role.get("tokens"));
        check.eq("role evidence directory comes from the artifact path", id + "--implementer-0", role.get("evidence_dir"));
        List<String> evidence = ((List<?>) role.get("evidence")).stream().map(f -> String.valueOf(((Map<?, ?>) f).get("path"))).toList();
        check.that("prompt, output and artifact are offered", evidence.containsAll(List.of("prompts/implementer.md",
                "raw/implementer.stdout.txt", "artifacts/implementer.json")));
        check.that("live views and ledgers are not offered as evidence", evidence.stream().noneMatch(p -> p.startsWith("view-") || p.endsWith(".jsonl")));
        List<?> commands = (List<?>) gate.get("commands");
        check.eq("gate commands are listed", 3, commands.size());
        check.eq("a red baseline command that was green before is a regression", "regression", ((Map<?, ?>) commands.get(0)).get("attribution"));
        check.eq("a red command outside the baseline has no earlier record", "no_baseline", ((Map<?, ?>) commands.get(1)).get("attribution"));
        check.that("a green command carries no attribution", !((Map<?, ?>) commands.get(2)).containsKey("attribution"));
        check.eq("gate duration sums its commands", 1700L, ((Number) gate.get("duration_ms")).longValue());
        check.eq("gate changed paths are counted", 2, ((Number) gate.get("changed_paths")).intValue());
        Map<?, ?> baseline = (Map<?, ?>) timeline.get("baseline");
        check.eq("baseline is recorded", true, baseline.get("recorded"));
        check.eq("baseline commands are read from its report", 1, ((List<?>) baseline.get("commands")).size());
        List<?> workflow = (List<?>) timeline.get("workflow");
        check.eq("a finished stage chip matches its card", "passed", ((Map<?, ?>) workflow.get(0)).get("state"));
        check.eq("a stage that ran and did not pass is failed, not still open", "failed", ((Map<?, ?>) workflow.get(1)).get("state"));
        check.eq("inapplicable stage", "skipped", ((Map<?, ?>) workflow.get(2)).get("state"));
        check.eq("a stage the run never reached is not still open", "not_reached", ((Map<?, ?>) workflow.get(3)).get("state"));
        check.eq("a verdict about an older tree is not still open", "earlier_candidate", ((Map<?, ?>) workflow.get(4)).get("state"));
        check.eq("a sent request that timed out may be billed", true,
                ((Map<?, ?>) ((List<?>) role.get("failed_attempts")).get(0)).get("may_be_billed"));
        check.eq("the run total says a call may be billed", true, ((Map<?, ?>) timeline.get("totals")).get("may_be_billed"));
        Map<?, ?> totals = (Map<?, ?>) timeline.get("totals");
        check.eq("known cost is the run's measured total, including preparation", 0.5, totals.get("cost_usd_known"));
        check.eq("one unpriced step is counted", 1L, ((Number) totals.get("unpriced_steps")).longValue());
        Object recorded = timeline.get("unpriced_calls");
        check.eq("unpriced calls agree with the run's own count when it has one",
                recorded instanceof Number n ? n.longValue() : 1L, ((Number) totals.get("unpriced_calls")).longValue());
        String json = Json.write(timeline);
        check.eq("only open contract gap IDs populate the waiver suggestions", List.of("contract acceptance / case 1"), timeline.get("contract_gap_ids"));
        check.eq("an unverified citation is on the run page", "file_missing",
                ((Map<?, ?>) ((List<?>) timeline.get("unverified_findings")).get(0)).get("verification_reason"));
        check.that("waiver suggestions contain only IDs",
                !Json.write(timeline.get("contract_gap_ids")).contains("FINDING_PROSE"));
        // The open findings are listed with their prose, so a review run reads as its report.
        List<?> findings = (List<?>) timeline.get("findings");
        check.that("open findings are on the run page", findings != null && !findings.isEmpty());
        check.that("each finding carries its message and stage", findings != null && findings.stream()
                .anyMatch(f -> "FINDING_PROSE".equals(((Map<?, ?>) f).get("message"))
                        && "contract_gap".equals(((Map<?, ?>) f).get("category"))
                        && ((Map<?, ?>) f).get("stage") != null));
        check.that("raw output paths and prose are not in the projection", !json.contains("SECRET_RAW_MARKER"));
        check.that("the person's note stays on the decision page", !json.contains("PRIVATE_NOTE_MARKER"));
        check.that("the command projection masks credential values", !json.contains("gate-credential-value"));
        check.contains("the reproduction report appears in the evidence list", Json.write(steps.get(1)), "reproduction-gate.json");

        String stoppedReview = "stopped-review";
        Files.createDirectories(runs.resolve(stoppedReview));
        Files.writeString(runs.resolve(stoppedReview + "/task-run.json"), Json.write(Map.of(
                "run_id", stoppedReview, "task_id", "demo", "ok", false, "reason", "finding_protocol_failure",
                "workflow", List.of(Map.of("stage", "review", "run", "role", "role", "reviewer")),
                "pending_stages", List.of(Map.of("stage", "review", "reason", "did_not_pass")),
                "steps", List.of(Map.of("step", "reviewer", "stage", "review", "ok", true, "code", "ok",
                        "profile", "reader", "blocking_findings", 1L)))));
        Map<String, Object> stoppedTimeline = RunTimeline.read(root, stoppedReview);
        check.eq("the failed review chip follows the workflow outcome", "failed",
                ((Map<?, ?>) ((List<?>) stoppedTimeline.get("workflow")).get(0)).get("state"));
        check.eq("the failed review card follows the workflow outcome", "failed",
                ((Map<?, ?>) ((List<?>) stoppedTimeline.get("steps")).get(0)).get("status"));
        check.that("a successful CLI call is not reported as the stop cause", !stoppedTimeline.containsKey("stop_causes"));

        // A run with no summary yet is read from its step directories and live views.
        String live = "run-live";
        Files.createDirectories(runs.resolve(live));
        Files.writeString(runs.resolve(live + "/run.json"), Json.write(Map.of("run_id", live, "task_id", "demo")));
        Path liveStep = Files.createDirectories(runs.resolve(live + "--implementer-0"));
        var self = ProcessHandle.current();
        Files.writeString(liveStep.resolve("view-implementer.json"), Json.write(Map.of("stage", "implement",
                "role", "implementer", "profile", "writer", "vendor", "acme", "view_state", "running",
                "controller_pid", self.pid(), "controller_started_at", self.info().startInstant().orElseThrow().toString(),
                "raw_stdout", "SECRET_RAW_MARKER")));
        Map<String, Object> running = RunTimeline.read(root, live);
        check.eq("a run with a live role view is running", "running", running.get("state"));
        check.eq("the live step is shown as running", "running", ((Map<?, ?>) ((List<?>) running.get("steps")).get(0)).get("status"));
        check.that("live projection carries no raw output", !Json.write(running).contains("SECRET_RAW_MARKER"));
        Files.writeString(liveStep.resolve("view-implementer.json"), Json.write(Map.of("stage", "implement",
                "view_state", "running", "controller_pid", -1L)));
        check.eq("a dead controller has its own state", "controller_stopped", RunTimeline.read(root, live).get("state"));
        // L7: reserved, no vendor yet, and its process is alive.
        String starting = "run-starting";
        Files.createDirectories(runs.resolve(starting));
        Files.writeString(runs.resolve(starting + "/run.json"), Json.write(Map.of("run_id", starting, "task_id", "demo",
                "controller_pid", self.pid(), "controller_started_at", self.info().startInstant().orElseThrow().toString())));
        check.eq("a reserved run whose process is alive is starting, not 'no results'", "starting",
                RunTimeline.read(root, starting).get("state"));
        Files.writeString(runs.resolve(starting + "/run.json"), Json.write(Map.of("run_id", starting, "task_id", "demo",
                "controller_pid", -1L)));
        // PR #71 review: stopped before its first step is said so, not "no results" with Stop offered forever.
        Map<String, Object> gone = RunTimeline.read(root, starting);
        check.eq("a reservation whose process is gone, with no step, has ended", "finished", gone.get("state"));
        check.eq("as a stop before its first step", "stopped_before_first_step", gone.get("reason"));
        check.eq("which is not a success", false, gone.get("ok"));
        // PR #71 review: one reading for the run panel and the Runs list.
        check.eq("nothing on disk reads as stopped before its first step", "stopped_before_first_step",
                RunTimeline.endedReading(runs, starting, Map.of("controller_pid", -1L)));
        Files.createDirectories(runs.resolve(starting + "--gates-0"));
        check.eq("a gate folder alone means the run had started", "controller_stopped",
                RunTimeline.endedReading(runs, starting, Map.of("controller_pid", -1L)));
        check.eq("and the panel agrees", "controller_stopped", RunTimeline.read(root, starting).get("state"));
        Files.delete(runs.resolve(starting + "--gates-0"));
        Files.writeString(runs.resolve(starting + "/run.json"), Json.write(Map.of("run_id", starting, "task_id", "demo",
                "controller_pid", self.pid(), "controller_started_at", self.info().startInstant().orElseThrow().toString())));
        // Between stages: the implementer finished, gates are running, no view is live.
        String between = "run-between";
        Files.createDirectories(runs.resolve(between));
        Files.writeString(runs.resolve(between + "/run.json"), Json.write(Map.of("run_id", between, "task_id", "demo",
                "controller_pid", self.pid(), "controller_started_at", self.info().startInstant().orElseThrow().toString())));
        Path betweenStep = Files.createDirectories(runs.resolve(between + "--implementer-0"));
        Files.writeString(betweenStep.resolve("view-implementer.json"), Json.write(Map.of("stage", "implement",
                "role", "implementer", "profile", "writer", "vendor", "acme", "view_state", "completed",
                "workflow_run_id", between,
                "controller_pid", self.pid(), "controller_started_at", self.info().startInstant().orElseThrow().toString())));
        check.eq("a live run between stages is running, not back to starting", "running",
                RunTimeline.read(root, between).get("state"));
        // A preflight stop: a summary without steps, and a decision waiting for a person.
        String preflight = "run-preflight";
        Files.createDirectories(runs.resolve(preflight));
        Files.writeString(runs.resolve(preflight + "/task-run.json"), Json.write(Map.of("run_id", preflight,
                "task_id", "demo", "ok", false, "reason", "run_preflight_failed")));
        new dev.oseer.approval.ApprovalStore(root).createFailure(preflight, "demo", "run_preflight_failed",
                runs.resolve(preflight + "/task-run.json"), null);
        check.eq("a preflight stop with a pending decision is awaiting that decision",
                RunTimeline.AWAITING_DECISION, RunTimeline.read(root, preflight).get("state"));
        String similar = live + "--second";
        Files.createDirectories(runs.resolve(similar));
        Files.writeString(runs.resolve(similar + "/run.json"), Json.write(Map.of("run_id", similar, "task_id", "demo")));
        Path similarStep = Files.createDirectories(runs.resolve(similar + "--reproduction-0"));
        Files.writeString(similarStep.resolve("reproduction-gate.json"), "{\"ok\":true}");
        check.eq("a CLI workflow id may include the step separator", similar, RunTimeline.read(root, similar).get("run_id"));
        check.eq("the live reproduction report is projected as passed", "passed",
                ((Map<?, ?>) ((List<?>) RunTimeline.read(root, similar).get("steps")).get(0)).get("status"));
        check.eq("a similar workflow id and its step are excluded", 1, ((List<?>) RunTimeline.read(root, live).get("steps")).size());
        refused(check, "a similarly named workflow's evidence", () -> RunTimeline.evidence(root, live,
                similar + "--reproduction-0", "reproduction-gate.json"));

        for (String bad : List.of("", "../x", "run-alpha--implementer-0", "missing", ".hidden", "a/b")) {
            boolean refused;
            try { RunTimeline.read(root, bad); refused = false; } catch (RunTimeline.NotFound expected) { refused = true; }
            check.that("run id '" + bad + "' is refused", refused);
        }

        var served = RunTimeline.evidence(root, id, id + "--implementer-0", "raw/implementer.stdout.txt");
        String text = new String(served.bytes(), StandardCharsets.UTF_8);
        check.eq("text evidence is plain text", "text/plain; charset=utf-8", served.contentType());
        check.that("an API-key shaped token is masked", !text.contains("ABCDEFGHIJKLMNOPQRSTUVWX01") && text.contains("[redacted]"));
        check.that("a bearer token is masked", !text.contains("abcdefghijklmnop12345"));
        check.that("an api_key assignment is masked", !text.contains("hunter2hunter2"));
        check.that("ordinary output survives", text.contains("working") && text.contains("done"));
        String unfinished = new String(RunTimeline.evidence(root, id, id + "--implementer-0", "raw/unfinished.stderr.txt").bytes(), StandardCharsets.UTF_8);
        check.eq("an unfinished PEM is masked through the end of the transcript", "before\n[redacted]", unfinished);
        check.eq("a real PNG is served as an image", "image/png",
                RunTimeline.evidence(root, id, id + "--visual-qa-0", "screenshots/800x600.png").contentType());
        refused(check, "a .png that is not a PNG", () -> RunTimeline.evidence(root, id, id + "--visual-qa-0", "screenshots/fake.png"));
        refused(check, "a .png with a partial signature", () -> RunTimeline.evidence(root, id, id + "--visual-qa-0", "screenshots/bad-signature.png"));
        refused(check, "a live view file", () -> RunTimeline.evidence(root, id, id + "--implementer-0", "view-implementer.json"));
        refused(check, "the ledger", () -> RunTimeline.evidence(root, id, id + "--implementer-0", "evidence.jsonl"));
        refused(check, "another run's directory", () -> RunTimeline.evidence(root, id, live + "--implementer-0", "prompts/implementer.md"));
        refused(check, "a parent path", () -> RunTimeline.evidence(root, id, id + "--implementer-0", "prompts/../../x.md"));
        try {
            Files.createSymbolicLink(implementer.resolve("prompts/linked.md"), root.resolve("outside.md"));
            Files.writeString(root.resolve("outside.md"), "outside");
            refused(check, "a symbolic link", () -> RunTimeline.evidence(root, id, id + "--implementer-0", "prompts/linked.md"));
        } catch (UnsupportedOperationException | java.io.IOException noLinks) {
            check.that("symbolic links unsupported here", true);
        }

        try (var dashboard = new Dashboard(root, 0); var client = HttpClient.newHttpClient()) {
            dashboard.start();
            var page = client.send(HttpRequest.newBuilder(URI.create(dashboard.url())).build(), HttpResponse.BodyHandlers.ofString());
            check.contains("the page has a tab list", page.body(), "role=\"tablist\"");
            for (String panel : List.of("board", "overview", "runs", "roles", "analytics", "connections")) {
                check.contains("panel " + panel + " exists", page.body(), "id=\"panel-" + panel + "\"");
            }
            check.that("the unreachable Next run panel is gone", !page.body().contains("id=\"panel-next\""));
            check.contains("the run timeline is on the page", page.body(), "id=\"run-detail\"");
            check.that("the frame never assigns innerHTML", !page.body().contains("innerHTML"));
            check.that("the frame loads nothing from another origin", !page.body().contains("src=\"http") && !page.body().contains("href=\"http"));
            check.contains("screenshots may be shown from this origin only", String.valueOf(page.headers().firstValue("Content-Security-Policy").orElse("")), "img-src 'self'");
            String token = page.body().replaceAll("(?s).*name=\"oseer-token\" content=\"([^\"]+)\".*", "$1");
            var detail = client.send(HttpRequest.newBuilder(URI.create(dashboard.url() + "api/runs/" + id)).build(), HttpResponse.BodyHandlers.ofString());
            check.eq("run detail is readable", 200, detail.statusCode());
            check.contains("run detail is the timeline", detail.body(), "\"evidence_dir\"");
            check.contains("JSON data retains literal translation markers", detail.body(), "Preserve {{t:shell.passed}} here");
            check.eq("an unknown run is 404", 404, client.send(HttpRequest.newBuilder(URI.create(dashboard.url() + "api/runs/nope")).build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode());
            String path = "evidence/" + id + "/" + id + "--implementer-0/prompts/implementer.md";
            check.eq("evidence needs the page token", 403, client.send(HttpRequest.newBuilder(URI.create(dashboard.url() + path)).build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode());
            check.eq("a wrong token is refused", 403, client.send(HttpRequest.newBuilder(URI.create(dashboard.url() + path + "?t=wrong")).build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode());
            var file = client.send(HttpRequest.newBuilder(URI.create(dashboard.url() + path + "?t=" + token)).build(), HttpResponse.BodyHandlers.ofString());
            check.eq("evidence with the token is served", 200, file.statusCode());
            check.eq("evidence body", "Do the task", file.body());
            check.eq("evidence is not sniffed", "nosniff", file.headers().firstValue("X-Content-Type-Options").orElse(""));
            var image = client.send(HttpRequest.newBuilder(URI.create(dashboard.url() + "evidence/" + id + "/" + id
                    + "--visual-qa-0/screenshots/800x600.png?t=" + token)).build(), HttpResponse.BodyHandlers.ofByteArray());
            check.eq("a screenshot is served as bytes", 10, image.body().length);
            var foreign = client.send(HttpRequest.newBuilder(URI.create(dashboard.url() + path + "?t=" + token))
                    .header("Origin", "https://example.invalid").build(), HttpResponse.BodyHandlers.ofString());
            check.eq("another origin cannot read evidence", 403, foreign.statusCode());
            var state = Json.parseObject(client.send(HttpRequest.newBuilder(URI.create(dashboard.url() + "api/state")).build(),
                    HttpResponse.BodyHandlers.ofString()).body());
            List<?> open = (List<?>) state.get("open_runs");
            check.that("a reserved run without a summary is listed as open", open.stream().anyMatch(r -> live.equals(((Map<?, ?>) r).get("run_id"))));
            check.that("a summarised run is not listed as open", open.stream().noneMatch(r -> id.equals(((Map<?, ?>) r).get("run_id"))));
            List<?> listed = (List<?>) state.get("runs");
            check.eq("the overview lists the starting run as starting", "starting", listed.stream()
                    .map(r -> (Map<?, ?>) r).filter(r -> starting.equals(r.get("run_id")))
                    .map(r -> r.get("state")).findFirst().orElse(null));
            check.eq("and a live run between stages as running", "running", listed.stream()
                    .map(r -> (Map<?, ?>) r).filter(r -> "run-between".equals(r.get("run_id")))
                    .map(r -> r.get("state")).findFirst().orElse(null));
            check.that("and the reservation's pid is not published", !Json.write(state).contains("controller_pid"));
        }
    }

    private interface Throwing { Object run() throws Exception; }

    private static void refused(Check check, String what, Throwing action) {
        boolean refused;
        try { action.run(); refused = false; }
        catch (RunTimeline.NotFound expected) { refused = true; }
        catch (Exception other) { refused = false; }
        check.that(what + " is not served", refused);
    }

    private static Map<String, Object> command(String command, int exit, long millis) {
        return Map.of("command", command, "exit_code", (long) exit, "timed_out", false, "duration_ms", millis);
    }
}
