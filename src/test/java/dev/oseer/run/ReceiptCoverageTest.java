package dev.oseer.run;

import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.util.List;
import java.util.Map;

/** Receipt rules that do not need a full task loop: writer subtasks and the gate fingerprint. */
public final class ReceiptCoverageTest implements Suite {
    @Override public String name() { return "receipt-coverage"; }

    @Override public void run(Check check) {
        check.that("an earlier failed subtask is not a passing dispatch",
                !KeptWriterTree.dispatched(List.of(
                        Map.of("step", "implementer", "stage", "implement", "ok", false,
                                "subtask_index", 1L, "subtasks_total", 2L),
                        Map.of("step", "implementer", "stage", "implement", "ok", false,
                                "subtask_index", 2L, "subtasks_total", 2L)),
                        "implement", 2));
        check.that("the last planned subtask may be the one that failed",
                KeptWriterTree.dispatched(List.of(
                        Map.of("step", "implementer", "stage", "implement", "ok", true,
                                "subtask_index", 1L, "subtasks_total", 2L),
                        Map.of("step", "implementer", "stage", "implement", "ok", false,
                                "subtask_index", 2L, "subtasks_total", 2L)),
                        "implement", 2));
        check.that("an earlier writer whose last subtask failed is not covered",
                !KeptWriterTree.dispatched(List.of(
                        Map.of("step", "implementer", "stage", "implement", "ok", true,
                                "subtask_index", 1L, "subtasks_total", 2L),
                        Map.of("step", "implementer", "stage", "implement", "ok", false,
                                "subtask_index", 2L, "subtasks_total", 2L)),
                        "implement", 2, true));
        check.that("a reviewer row with the same stage name is not an implementer receipt",
                !KeptWriterTree.dispatched(List.of(
                        Map.of("step", "reviewer", "stage", "implement", "ok", true)),
                        "implement", 0));
        check.that("a role field names the implementer when step is absent",
                KeptWriterTree.dispatched(List.of(
                        Map.of("role", "implementer", "stage", "implement", "ok", true)),
                        "implement", 0, true));
        Map<String, Object> kept = new java.util.LinkedHashMap<>();
        kept.put("step", "implementer");
        kept.put("stage", "implement");
        kept.put("ok", true);
        kept.put("code", "writer_tree_kept");
        check.that("a kept row is not a dispatch", !KeptWriterTree.dispatched(List.of(kept), "implement", 0));
        check.that("a dry-run row is not a dispatch",
                !KeptWriterTree.dispatched(List.of(
                        Map.of("step", "implementer", "stage", "implement", "ok", true, "dry_run", true)),
                        "implement", 0));
        check.that("a reused row is not a dispatch",
                !KeptWriterTree.dispatched(List.of(
                        Map.of("step", "implementer", "stage", "implement", "ok", true, "reused_from", "old")),
                        "implement", 0));

        Map<String, Object> gates = Map.of("step", "gates", "ok", true, "candidate_fingerprint", "verified");
        check.eq("an ordinary run stays bound to the live tree after a repair", "live-and-different",
                LoopSettlement.fingerprintForSuccess(List.of(gates), "live-and-different", false));
        check.eq("a kept tree uses the fingerprint the gates checked when it still matches", "verified",
                LoopSettlement.fingerprintForSuccess(List.of(gates), "verified", true));
        check.eq("a kept tree does not settle when the verified gate is not the live tree", null,
                LoopSettlement.fingerprintForSuccess(List.of(gates), "live-and-different", true));
        check.eq("a kept tree does not settle when no gates receipt recorded a fingerprint", null,
                LoopSettlement.fingerprintForSuccess(List.of(Map.of("step", "gates", "ok", true)), "live", true));
        check.eq("an ordinary run with no gates receipt still uses the live tree", "live",
                LoopSettlement.fingerprintForSuccess(List.of(Map.of("step", "gates", "ok", true)), "live", false));
        check.eq("a failing gates step does not supply the fingerprint", null,
                LoopSettlement.fingerprintForSuccess(
                        List.of(Map.of("step", "gates", "ok", false, "candidate_fingerprint", "old")), "live", true));
        Map<String, Object> reused = new java.util.LinkedHashMap<>();
        reused.put("step", "gates");
        reused.put("ok", true);
        reused.put("reused_from", "earlier");
        reused.put("candidate_fingerprint", "stale");
        Map<String, Object> dry = Map.of("step", "gates", "ok", true, "dry_run", true,
                "candidate_fingerprint", "preview");
        check.eq("a reused gate row is not the kept-tree receipt", "verified",
                LoopSettlement.fingerprintForSuccess(List.of(gates, reused), "verified", true));
        check.eq("a dry-run gate row is not the kept-tree receipt", "verified",
                LoopSettlement.fingerprintForSuccess(List.of(gates, dry), "verified", true));
        check.eq("only a reused gate row does not settle a kept tree", null,
                LoopSettlement.fingerprintForSuccess(List.of(reused), "stale", true));

        java.util.Map<String, Object> attempt = new java.util.LinkedHashMap<>();
        attempt.put("profile", "local-impl");
        attempt.put("vendor", "anthropic");
        java.util.Map<String, Object> summary = new java.util.LinkedHashMap<>();
        CandidateWriters writers = new CandidateWriters(java.nio.file.Path.of("."), "r", null, "base", summary);
        writers.recordWriterOutcome(new dev.oseer.role.RoleRunner.Outcome(true, "ok", "implementer",
                "local-impl", "local", java.util.Map.of(), null,
                java.util.Map.of("read_only", false, "vendor_attempts", java.util.List.of(attempt))));
        check.eq("a proven writer override is the writer set", java.util.List.of("anthropic"),
                summary.get("writer_vendors"));
        java.util.Map<String, Object> unproven = new java.util.LinkedHashMap<>();
        unproven.put("profile", "local-impl");
        unproven.put("developer_unproven", true);
        java.util.Map<String, Object> unknownSummary = new java.util.LinkedHashMap<>();
        CandidateWriters unknownWriters = new CandidateWriters(java.nio.file.Path.of("."), "r2", null, "base",
                unknownSummary);
        unknownWriters.recordWriterOutcome(new dev.oseer.role.RoleRunner.Outcome(true, "ok", "implementer",
                "local-impl", "local", java.util.Map.of(), null,
                java.util.Map.of("read_only", false, "vendor_attempts", java.util.List.of(unproven))));
        check.eq("an unproven writer override is not a known vendor", java.util.List.of(),
                unknownSummary.get("writer_vendors"));
        check.that("and the provenance stays unknown",
                String.valueOf(unknownSummary.get("writer_provenance")).startsWith("unknown"));
    }
}
