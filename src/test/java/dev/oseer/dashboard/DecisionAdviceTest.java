package dev.oseer.dashboard;

import dev.oseer.approval.HumanDecision;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * The coordinator's recommendation is a rule over the run's own evidence. What it is sure of
 * it may answer alone when the person trusted it; anything else waits for the person.
 */
public final class DecisionAdviceTest implements Suite {
    @Override public String name() { return "decision-advice"; }

    private static HumanDecision decision(HumanDecision.Kind kind, String reason) {
        Instant now = Instant.parse("2026-12-12T10:00:00Z");
        return new HumanDecision(HumanDecision.SCHEMA_VERSION, "run-1", "task-1", HumanDecision.State.PENDING,
                kind, reason, kind.optionsFor(reason), now, now, "task-run.json", "fp", null, null, null, null);
    }

    private static Map<String, Object> findings(Map<String, Object>... found) {
        return Map.of("finding_history", List.of(Map.of("stage", "review", "findings", List.of(found))));
    }

    @Override public void run(Check check) throws Exception {
        DecisionAdvice clean = DecisionAdvice.recommend(decision(HumanDecision.Kind.SUCCESS, "passed"), Map.of());
        check.eq("a clean success is accepted", "accept", clean.option());
        check.that("and the coordinator is sure", clean.sure());

        DecisionAdvice minor = DecisionAdvice.recommend(decision(HumanDecision.Kind.SUCCESS, "passed"),
                findings(Map.of("severity", "P3", "category", "product_defect", "message", "nit")));
        check.eq("minor notes do not block acceptance", "accept", minor.option());

        DecisionAdvice mustFix = DecisionAdvice.recommend(decision(HumanDecision.Kind.SUCCESS, "passed"),
                findings(Map.of("severity", "P1", "category", "product_defect", "message", "the light never turns green")));
        check.eq("a must-fix finding sends the work back", "reject", mustFix.option());
        check.that("with the finding in the note the writer reads", mustFix.note().contains("the light never turns green"));

        DecisionAdvice closed = DecisionAdvice.recommend(decision(HumanDecision.Kind.SUCCESS, "passed"),
                findings(Map.of("severity", "P1", "category", "product_defect", "message", "x", "status", "closed")));
        check.eq("a closed finding does not count", "accept", closed.option());

        DecisionAdvice quota = DecisionAdvice.recommend(decision(HumanDecision.Kind.FAILURE, "role_quota_exhausted"), Map.of());
        check.eq("a temporary stop is retried", "retry", quota.option());
        check.that("surely", quota.sure());
        // PR #70 review m2: a failed model check fails the same way again; it is not retried unattended.
        DecisionAdvice broken = DecisionAdvice.recommend(decision(HumanDecision.Kind.FAILURE, "model_check_failed"), Map.of());
        check.that("a failed model check is not a sure retry", !broken.sure());
        // PR #70 live L8: a stage with no model is named, with what its check said, and is not retried unattended.
        DecisionAdvice noModel = DecisionAdvice.recommend(decision(HumanDecision.Kind.FAILURE, "model_selection_unavailable"),
                Map.of("unavailable_role", Map.of("stage", "look", "role", "visual_qa", "code", "no_admissible_model",
                        "rejected_profiles", Map.of("agy-visual-qa", "model_check_failed"),
                        "check_codes", Map.of("agy-visual-qa", "check_quota_exhausted"))));
        check.that("a stage with no model is left to the person", !noModel.sure());
        check.contains("naming the stage, profile and check", noModel.reason(), "look (agy-visual-qa: check_quota_exhausted)");
        var causes = RunTimeline.unavailableRoleCauses(Map.of("stage", "look", "code", "no_admissible_model",
                "rejected_profiles", Map.of("agy-visual-qa", "model_check_failed"),
                "check_codes", Map.of("agy-visual-qa", "check_quota_exhausted")));
        check.eq("the run's stop names the refused profile and what its check said",
                java.util.List.of(Map.of("stage", "look", "profile", "agy-visual-qa", "code", "check_quota_exhausted")), causes);
        DecisionAdvice protocol = DecisionAdvice.recommend(decision(HumanDecision.Kind.FAILURE, "vendor_protocol_failed"), Map.of());
        check.eq("an unusable vendor answer advises retry, like the run's next step", "retry", protocol.option());
        check.that("but not unattended", !protocol.sure());
        // PR #71 review: one rule for "Accept gap" wherever a decision is shown.
        check.eq("no open contract gap, no Accept gap", java.util.List.of("retry", "abort", "advance"),
                DecisionPageRenderer.offeredOptions(java.util.List.of("retry", "abort", "advance", "waive"), Map.of()));
        check.that("an open contract gap keeps it", DecisionPageRenderer.offeredOptions(java.util.List.of("retry", "waive"),
                findings(Map.of("severity", "P1", "category", "contract_gap", "id", "g1", "message", "gap"))).contains("waive"));
        check.that("codes match on whole words", !DecisionAdvice.transientStop("antiquotation_failed")
                && DecisionAdvice.transientStop("infrastructure_failure") && DecisionAdvice.transientStop("rate_limited"));

        DecisionAdvice defects = DecisionAdvice.recommend(decision(HumanDecision.Kind.FAILURE, "blocking_findings_remain"),
                findings(Map.of("severity", "P1", "category", "contract_gap", "id", "g1", "message", "gap"),
                        Map.of("severity", "P2", "category", "product_defect", "message", "bug")));
        check.eq("product defects get another attempt", "retry", defects.option());

        DecisionAdvice gap = DecisionAdvice.recommend(decision(HumanDecision.Kind.FAILURE, "blocking_findings_remain"),
                findings(Map.of("severity", "P1", "category", "contract_gap", "id", "g1", "message", "gap")));
        check.eq("a lone contract gap is accepted as a gap", "waive", gap.option());
        check.eq("naming the finding", "g1", gap.finding());
        check.that("but accepting an unverified check stays the person's, even under trust", !gap.sure());

        Map<String, Object> reviewed = new java.util.HashMap<>(findings(
                Map.of("severity", "P1", "category", "product_defect", "message", "the light never turns green")));
        reviewed.put("mode", "review");
        DecisionAdvice reviewOnly = DecisionAdvice.recommend(decision(HumanDecision.Kind.FAILURE, "blocking_findings_remain"), reviewed);
        check.that("a review's defects are not retried: no writer runs to fix them", !"retry".equals(reviewOnly.option()));
        check.that("they wait for the person", !reviewOnly.sure());

        DecisionAdvice gaps = DecisionAdvice.recommend(decision(HumanDecision.Kind.FAILURE, "blocking_findings_remain"),
                findings(Map.of("severity", "P1", "category", "contract_gap", "id", "g1", "message", "gap"),
                        Map.of("severity", "P1", "category", "contract_gap", "id", "g2", "message", "gap")));
        check.that("several gaps wait for the person", !gaps.sure());

        DecisionAdvice unknown = DecisionAdvice.recommend(decision(HumanDecision.Kind.FAILURE, "writer_failed_mysteriously"), Map.of());
        check.eq("an unexplained failure is not answered alone", false, unknown.sure());

        DecisionAdvice desktop = DecisionAdvice.recommend(
                decision(HumanDecision.Kind.FAILURE, HumanDecision.WRITER_BLOCKED_BY_HOST_DESKTOP), Map.of());
        check.eq("a sandbox-only stop goes on to the gates", HumanDecision.ADVANCE_TO_GATES, desktop.option());

        check.eq("a vendor running out is switched", "switch",
                DecisionAdvice.recommend(decision(HumanDecision.Kind.FAILOVER, "quota"), Map.of()).option());
        DecisionAdvice objected = DecisionAdvice.recommend(
                decision(HumanDecision.Kind.PREPARATION, "plan_review_findings_remain"), Map.of());
        check.eq("a plan the reviewer still objects to is drafted again", "replan", objected.option());
        check.contains("because the reviewer objects", objected.reason(), "objects");
        DecisionAdvice stalled = DecisionAdvice.recommend(decision(HumanDecision.Kind.PREPARATION, "role_stalled"), Map.of());
        check.eq("a stalled planner plans again", "replan", stalled.option());
        check.that("surely, and not blamed on the reviewer", stalled.sure() && !stalled.reason().contains("objects"));
        check.that("an unknown preparation stop waits for the person",
                !DecisionAdvice.recommend(decision(HumanDecision.Kind.PREPARATION, "planner_wrote_nonsense"), Map.of()).sure());
        DecisionAdvice contract = DecisionAdvice.recommend(decision(HumanDecision.Kind.CONTRACT_CHANGE, "x"), Map.of());
        check.that("a contract change is always the person's", !contract.sure());
        check.that("no decision, no advice", DecisionAdvice.recommend(null, Map.of()) == null);
        check.eq("the view the cards read", Map.of("option", "accept", "reason", clean.reason(), "sure", true), clean.toMap());
    }
}
