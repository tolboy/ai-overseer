package dev.oseer.planreview;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Renders derived human-readable ({@code decision-brief.md}) and machine-readable
 * ({@code decision-brief.json}) briefs from a round's immutable manifest, receipts, and diagnostics.
 */
public final class DecisionBriefRenderer {

    private DecisionBriefRenderer() {}

    public static Map<String, Object> buildJson(
            String runId,
            int round,
            Map<String, Object> manifest,
            Map<String, Object> assignment,
            Map<String, Object> origin,
            PlanReviewEvaluator.Evaluation evaluation,
            List<Map<String, Object>> acceptedReceipts,
            List<Map<String, Object>> diagnostics) {
        Map<String, Object> brief = new LinkedHashMap<>();
        brief.put("schemaVersion", (long) PlanReviewBundle.SCHEMA_VERSION);
        brief.put("runId", runId);
        brief.put("round", (long) round);
        brief.put("decisionId", assignment.get("decisionId"));
        brief.put("targetScope", manifest.get("targetScope"));
        brief.put("goal", manifest.get("goal"));
        brief.put("planFilename", manifest.get("planFilename"));
        brief.put("revisionHash", assignment.get("revisionHash"));
        brief.put("rubricHash", assignment.get("rubricHash"));
        brief.put("contextHash", assignment.get("contextHash"));
        brief.put("assignmentId", assignment.get("assignmentId"));
        brief.put("status", evaluation.status().name());
        brief.put("reason", evaluation.reason());
        brief.put("evaluation", evaluation.toMap());
        brief.put("origin", origin == null ? Map.of() : origin);
        brief.put("receiptCount", (long) acceptedReceipts.size());
        brief.put("receipts", acceptedReceipts);
        brief.put("diagnostics", diagnostics);
        brief.put("nextAction", nextActionFor(evaluation.status(), runId));
        return brief;
    }

    @SuppressWarnings("unchecked")
    public static String renderMarkdown(Map<String, Object> brief) {
        StringBuilder md = new StringBuilder();
        String status = String.valueOf(brief.get("status"));
        md.append("# Plan Review Decision Brief · `").append(brief.get("runId")).append("`\n\n");
        md.append("- **Status:** `").append(status).append("` (`").append(brief.get("reason")).append("`)\n");
        md.append("- **Decision / Scope:** `").append(brief.get("decisionId")).append("` · `")
                .append(brief.get("targetScope")).append("` (round ").append(brief.get("round")).append(")\n");
        Object goal = brief.get("goal");
        if (goal instanceof String text && !text.isBlank()) {
            md.append("- **Goal:** ").append(text).append('\n');
        }
        md.append("- **Plan Snapshot:** `").append(brief.get("planFilename")).append("`\n");
        md.append("- **Revision SHA-256:** `").append(brief.get("revisionHash")).append("`\n");
        md.append("- **Context SHA-256:** `").append(brief.get("contextHash")).append("`\n");
        md.append("- **Assignment ID:** `").append(brief.get("assignmentId")).append("`\n");

        Map<String, Object> evaluation = (Map<String, Object>) brief.get("evaluation");
        Map<String, Object> coverage = (Map<String, Object>) evaluation.get("coverage");
        Map<String, Object> participation = (Map<String, Object>) evaluation.get("participation");
        md.append("- **Coverage / Participation:** ")
                .append(coverage.get("numerator")).append('/').append(coverage.get("denominator"))
                .append(" covered · ")
                .append(participation.get("numerator")).append('/').append(participation.get("denominator"))
                .append(" participating\n");

        if (brief.get("origin") instanceof Map<?, ?> origin && origin.get("declaredAuthor") != null) {
            md.append("- **Declared Author (unverified claim):** `").append(origin.get("declaredAuthor")).append("`\n");
        }
        md.append('\n');

        List<Map<String, Object>> receipts = (List<Map<String, Object>>) brief.get("receipts");
        if (Boolean.TRUE.equals(evaluation.get("conflict"))) {
            md.append("## Conflict Detected\n\n");
            md.append("Multiple distinct valid receipts were imported for the same assignment. ")
                    .append("All saved receipts remain preserved; operator resolution is required.\n\n");
            for (int index = 0; index < receipts.size(); index++) {
                appendReceiptSection(md, "Receipt #" + (index + 1), receipts.get(index));
            }
        } else if (receipts.size() == 1) {
            appendReceiptSection(md, "Accepted Review Receipt", receipts.get(0));
        } else {
            md.append("## Review Status\n\n");
            md.append("No valid receipt has been accepted yet.\n\n");
        }

        List<Map<String, Object>> diagnostics = (List<Map<String, Object>>) brief.get("diagnostics");
        if (diagnostics != null && !diagnostics.isEmpty()) {
            md.append("## Rejected Import Attempts (").append(diagnostics.size()).append(")\n\n");
            for (Map<String, Object> diag : diagnostics) {
                md.append("- `").append(diag.get("importedAt")).append("` [").append(diag.get("layer"))
                        .append("]: ").append(diag.get("errors")).append('\n');
            }
            md.append('\n');
        }

        md.append("## Next Step\n\n");
        md.append(brief.get("nextAction")).append('\n');
        return md.toString();
    }

    @SuppressWarnings("unchecked")
    private static void appendReceiptSection(StringBuilder md, String heading, Map<String, Object> receipt) {
        Map<String, Object> payload = (Map<String, Object>) receipt.get("payload");
        md.append("## ").append(heading).append("\n\n");
        md.append("- **Transport / Assurance:** `").append(receipt.get("transport")).append("` / `")
                .append(receipt.get("assurance")).append("`\n");
        if (receipt.get("requestedModel") instanceof String requested) {
            md.append("- **Requested Model:** ").append(requested).append('\n');
        }
        if (receipt.get("sessionModel") instanceof String session) {
            md.append("- **CLI Session Model:** ").append(session).append('\n');
        }
        if (receipt.get("modelReported") instanceof String reported) {
            md.append("- **Model Reported at Completion:** ").append(reported).append('\n');
        }
        if (receipt.get("reviewerClaim") != null) {
            md.append("- **Declared Reviewer (unverified claim):** `").append(receipt.get("reviewerClaim")).append("`\n");
        }
        md.append("- **Canonical Payload SHA-256:** `").append(receipt.get("canonicalPayloadSha256")).append("`\n");
        md.append("- **Verdict / Severity:** `").append(payload.get("verdict")).append("` / `")
                .append(payload.get("severity")).append("`\n");
        md.append("- **Reason:** ").append(payload.get("reason")).append('\n');
        md.append("- **Evidence Refs:** `").append(payload.get("evidenceRefs")).append("`\n");
        if (payload.get("amendment") != null) {
            md.append("\n### Proposed Amendment\n\n").append(payload.get("amendment")).append('\n');
        }
        if (payload.get("objection") != null) {
            md.append("\n### Blocking Objection\n\n").append(payload.get("objection")).append('\n');
        }
        if (payload.get("abstention") != null) {
            md.append("\n### Abstention\n\n").append(payload.get("abstention")).append('\n');
        }
        if (payload.get("experiment") instanceof Map<?, ?> exp) {
            md.append("\n### Required Spike Experiment\n\n");
            md.append("- **Hypothesis:** ").append(exp.get("hypothesis")).append('\n');
            md.append("- **Procedure:** ").append(exp.get("procedure")).append('\n');
            md.append("- **Criterion:** ").append(exp.get("criterion")).append('\n');
        }
        md.append('\n');
    }

    private static String nextActionFor(PlanReviewEvaluator.Status status, String runId) {
        return switch (status) {
            case AWAITING_REVIEW -> "Send round-1/prompt.md to an independent reviewer and import the reply via "
                    + "`oseer plan-review import --run-id " + runId + " --response <file.json>`.";
            case HOLD -> "Inspect unsettled dispatch intent before taking any further action; do not auto-retry.";
            case INCOMPLETE_REVIEW -> "Resolve incomplete/conflicting review (inspect diagnostics or conflict receipts) "
                    + "before treating this revision as reviewed.";
            case SPIKE_REQUIRED -> "Run the specified spike experiment before revising or approving this plan.";
            case RECONCILE_R2 -> "Address blocking findings in a bounded Round-2 reconciliation or resolve manually.";
            case DISAGREEMENT_REMAINS -> "Review the blocking findings above and decide whether to revise the plan "
                    + "(new export run) or document an explicit human decision.";
            case NO_BLOCKERS -> "No blocking findings on this exact revision. Human owner decides whether to ratify "
                    + "and proceed.";
        };
    }
}
