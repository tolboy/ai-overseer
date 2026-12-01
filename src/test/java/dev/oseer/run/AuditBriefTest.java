package dev.oseer.run;

import dev.oseer.json.Json;
import dev.oseer.role.RoleRunner;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * #31 (review finding 4): an audit counts repairable findings from the findings themselves,
 * not from headings in the rendered brief, and only the ones a fix round would repair.
 */
public final class AuditBriefTest implements Suite {
    @Override public String name() { return "audit-brief"; }

    @Override public void run(Check check) throws Exception {
        // Round-3 nit 5: the preparation summary must not say review is not required above a
        // review-fix audit that will run.
        check.contains("review-fix requires a review whatever the risk table says",
                PreparationContextBuilder.riskLine("medium", false, true), "review is required by mode review-fix");
        check.contains("an ordinary medium task under required_for_risk [high] is not reviewed",
                PreparationContextBuilder.riskLine("medium", false, false), "review is not required");
        check.contains("a risk the table names is reviewed", PreparationContextBuilder.riskLine("high", true, false),
                "Risk: high — review is required.");
        Path root = Files.createTempDirectory("oseer-audit-brief-").toRealPath();
        RepairBrief.Audit clean = audit(root, "clean.json", Map.of("verdict", "approve",
                "summary", "## Overview\nAll good.\n## Notes\nNothing to repair.", "findings", List.of()));
        check.eq("a heading in the reviewer's summary is not a finding", 0L, clean.findings());
        check.contains("even though the brief carries it", clean.brief(), "## Overview");

        RepairBrief.Audit gap = audit(root, "gap.json", Map.of("verdict", "request_changes",
                "summary", "The task is underspecified.", "findings", List.of(Map.of(
                        "id", "F-1", "severity", "P1", "category", "contract_gap",
                        "message", "the acceptance does not test the export",
                        "expected", "a check for the export", "actual", "none"))));
        check.eq("a contract gap is not the writer's to repair", 0L, gap.findings());
        check.that("and is left out of the writer's brief", !gap.brief().contains("F-1"));
    }

    private static RepairBrief.Audit audit(Path root, String name, Map<String, Object> artifact) throws Exception {
        Files.writeString(root.resolve(name), Json.write(artifact));
        RoleRunner.Outcome outcome = new RoleRunner.Outcome(true, "ok", "reviewer", "p", "v", Map.of(), null,
                Map.of("artifact_path", name));
        return RepairBrief.auditContext(root, outcome, Set.of("P1"), List.of(), false);
    }
}
