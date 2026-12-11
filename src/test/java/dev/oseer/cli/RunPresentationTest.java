package dev.oseer.cli;

import dev.oseer.run.TaskLoop;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.util.List;
import java.util.Map;

/** Fields a dry run records must survive the projection the CLI prints. */
public final class RunPresentationTest implements Suite {
    @Override public String name() { return "run-presentation"; }

    @Override public void run(Check check) {
        TaskLoop.Outcome outcome = new TaskLoop.Outcome(true, "dry_run", "preview", null, Map.of(
                "would_stop", "independent_review_unavailable",
                "cast", List.of(Map.of("stage", "prepare", "profile", "plan-alt")),
                "skipped_stages", List.of(Map.of("stage", "prepare", "reason", "contract_reused")),
                "resolution", "live routing can pick another vendor",
                "routing_warning", "independent_review_unavailable"));
        Map<String, Object> report = RunPresentation.runReport(outcome, "run-1", "report.json");
        check.eq("would_stop reaches the CLI report", "independent_review_unavailable", report.get("would_stop"));
        check.that("cast reaches the CLI report", report.get("cast") instanceof List<?> rows
                && !rows.isEmpty());
        check.that("skipped_stages reaches the CLI report", report.get("skipped_stages") instanceof List<?> skipped
                && !skipped.isEmpty());
        check.eq("resolution reaches the CLI report", "live routing can pick another vendor", report.get("resolution"));
        check.eq("a routing warning reaches the CLI report",
                "independent_review_unavailable", report.get("routing_warning"));
    }
}
