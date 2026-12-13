package dev.oseer.dashboard;

import dev.oseer.approval.HumanDecision;
import dev.oseer.ledger.Findings;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The coordinator's recommendation for one pending decision: which option, why, and whether it
 * is sure enough to answer by itself when the person trusted it for the run.
 *
 * Rules over the run's own evidence, not a model: what the reviewers left open, what stopped
 * the run, which options the decision offers. A person can read every reason, and the same
 * evidence always gives the same answer. A decision the rules cannot settle (an unexplained
 * failure, a contract change) is marked unsure and waits for the person even under trust.
 */
public record DecisionAdvice(String option, String reason, String note, boolean sure, String finding) {

    /** Severities that block acceptance: the reviewers' "must fix". */
    static final List<String> BLOCKING = List.of("P1", "CRITICAL", "HIGH");

    public static DecisionAdvice recommend(HumanDecision decision, Map<String, Object> summary) {
        if (decision == null) return null;
        Map<String, Object> evidence = summary == null ? Map.of() : summary;
        List<Map<String, Object>> open = Findings.openByStage(evidence);
        List<Map<String, Object>> blocking = new ArrayList<>();
        for (Map<String, Object> finding : open) {
            if (BLOCKING.contains(String.valueOf(finding.get("severity")).toUpperCase(Locale.ROOT))) blocking.add(finding);
        }
        String reason = String.valueOf(decision.reason()).toLowerCase(Locale.ROOT);
        List<String> options = decision.options();
        // A review runs no writer: its findings are the result, and nobody is there to fix them.
        boolean reviewOnly = "review".equals(evidence.get("mode"));
        DecisionAdvice advice = switch (decision.kind()) {
            case SUCCESS -> reviewOnly && !blocking.isEmpty() ? reviewFindings(blocking)
                    : blocking.isEmpty()
                    ? new DecisionAdvice("accept", open.isEmpty()
                            ? "Checks passed and the reviewers left nothing open."
                            : "Checks passed; the reviewers left only minor notes (" + open.size() + ").", "", true, null)
                    : new DecisionAdvice("reject", blocking.size() + " must-fix finding(s) are still open, so the writer fixes them first.",
                            fixNote(blocking), true, null);
            case FAILOVER -> new DecisionAdvice("switch",
                    "A vendor ran out mid-run; the work so far is kept and another vendor finishes it.", "", true, null);
            case PREPARATION -> preparation(reason);
            case CONTRACT_CHANGE -> new DecisionAdvice("abort",
                    "The run wants to change what was agreed. That is the person's call.", "", false, null);
            case FAILURE -> reviewOnly && !open.isEmpty() && reason.contains("blocking_findings")
                    ? reviewFindings(open) : failure(decision, reason, open, blocking, evidence);
        };
        if (advice == null || !options.contains(advice.option())) {
            return new DecisionAdvice(options.isEmpty() ? "" : options.get(0),
                    "No rule covers this stop; read the evidence and decide.", "", false, null);
        }
        return advice;
    }

    /**
     * A retry of a review pays the reviewers to read the same unchanged tree again: there is no
     * writer to act on what they found. The findings go to the person.
     */
    private static DecisionAdvice reviewFindings(List<Map<String, Object>> findings) {
        return new DecisionAdvice("abort", "This was a review: its " + findings.size()
                + " finding(s) are the result, and no writer runs to fix them. Read them and decide.",
                fixNote(findings), false, null);
    }

    private static DecisionAdvice preparation(String reason) {
        if (reason.contains("findings") || reason.contains("objection") || reason.contains("rejected")) {
            return new DecisionAdvice("replan",
                    "The plan reviewer still objects; the planner drafts again with its objections.", "", true, null);
        }
        if (transientStop(reason)) {
            return new DecisionAdvice("replan", "Planning stopped for a temporary reason (" + reason
                    + ", e.g. a vendor at capacity); planning again.", "", true, null);
        }
        return new DecisionAdvice("replan", "Planning stopped (" + reason + "); planning again is the safe next step.",
                "", false, null);
    }

    /**
     * Whether a stop code names a temporary condition, matched on whole words of the code
     * ({@code role_quota_exhausted} has the word {@code quota}). A failed model check is not
     * one: a broken binary, a wrong model or a signed-out CLI fails the same way every time,
     * and retrying it under trust only spent the coordinator's answers.
     */
    static boolean transientStop(String reason) {
        String words = "_" + String.valueOf(reason).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_") + "_";
        for (String transient_ : List.of("quota", "rate_limit", "rate_limited", "session_limit", "timeout", "timed_out",
                "stalled", "capacity", "unavailable", "network", "overloaded", "infra", "infrastructure")) {
            if (words.contains("_" + transient_ + "_")) return true;
        }
        return false;
    }

    private static DecisionAdvice failure(HumanDecision decision, String reason, List<Map<String, Object>> open,
                                          List<Map<String, Object>> blocking, Map<String, Object> evidence) {
        if (HumanDecision.WRITER_BLOCKED_BY_HOST_DESKTOP.equals(decision.reason())) {
            return new DecisionAdvice(HumanDecision.ADVANCE_TO_GATES,
                    "Only the sandbox's missing desktop stopped the writer, and the checks passed outside it.", "", true, null);
        }
        if (reason.contains("model_selection_unavailable") && evidence.get("unavailable_role") instanceof Map<?, ?> gap) {
            // Name what has no model. A quota that ran out returns in hours, not on a retry now,
            // so the coordinator does not spend the planner again on it.
            String named = describeGap(gap);
            return new DecisionAdvice("retry", "No model is available for " + named
                    + ". Retry once it is back, or pick another profile for that stage.", "", false, null);
        }
        if (transientStop(reason)) {
            return new DecisionAdvice("retry", "The stop looks temporary (" + decision.reason() + "); trying again.", "", true, null);
        }
        // The vendor answered with something nobody could use. The run's Next step offers a
        // retry for exactly this; the advice agrees, but does not answer it unattended, since
        // the same model may fail the same way (PR #70 live review M8).
        if (reason.equals("vendor_protocol_failed") || reason.equals("vendor_call_failed")) {
            return new DecisionAdvice("retry", "The vendor's answer could not be used (" + decision.reason()
                    + "). Retrying may work; if it fails again, pick another profile for that stage.", "", false, null);
        }
        if (reason.contains("blocking_findings")) {
            List<String> gaps = new ArrayList<>();
            boolean product = false;
            // Every open finding: the run already judged them blocking, whatever their label.
            for (Map<String, Object> finding : open) {
                if ("contract_gap".equals(finding.get("category"))) {
                    if (finding.get("id") instanceof String id && !id.isBlank() && !gaps.contains(id)) gaps.add(id);
                } else {
                    product = true;
                }
            }
            if (product) {
                return new DecisionAdvice("retry", "Reviewers found defects in the product; the writer gets another attempt with them.",
                        fixNote(open), true, null);
            }
            if (gaps.size() == 1) {
                // Accepting a gap means nobody verifies that check: the person's call, even under trust.
                return new DecisionAdvice("waive", "Only a gap in the agreed checks is open, not a defect in the product; "
                        + "accepting it means that check goes unverified, so it is your decision.",
                        "", false, gaps.get(0));
            }
            if (!gaps.isEmpty()) {
                return new DecisionAdvice("waive", gaps.size() + " gaps in the agreed checks are open; pick which to accept.",
                        "", false, gaps.get(0));
            }
        }
        return new DecisionAdvice("abort", "The run failed for a reason the coordinator cannot judge (" + decision.reason() + ").",
                "", false, null);
    }

    static String describeGap(Map<?, ?> gap) {
        StringBuilder text = new StringBuilder("stage ").append(gap.get("stage"));
        Map<?, ?> checks = gap.get("check_codes") instanceof Map<?, ?> m ? m : Map.of();
        if (gap.get("rejected_profiles") instanceof Map<?, ?> rejected && !rejected.isEmpty()) {
            List<String> parts = new ArrayList<>();
            for (var entry : rejected.entrySet()) {
                Object said = checks.get(entry.getKey());
                parts.add(entry.getKey() + ": " + (said != null ? said : entry.getValue()));
            }
            text.append(" (").append(String.join(", ", parts)).append(")");
        }
        return text.toString();
    }

    private static String fixNote(List<Map<String, Object>> findings) {
        StringBuilder note = new StringBuilder("Coordinator: fix these before review again:");
        int shown = 0;
        for (Map<String, Object> finding : findings) {
            if (shown++ == 5) break;
            String message = String.valueOf(finding.get("message")).strip();
            if (message.length() > 300) message = message.substring(0, 300) + "...";
            note.append("\n- ").append(message);
        }
        return note.toString();
    }

    public Map<String, Object> toMap() {
        Map<String, Object> view = new java.util.LinkedHashMap<>();
        view.put("option", option);
        view.put("reason", reason);
        view.put("sure", sure);
        if (finding != null) view.put("finding", finding);
        return view;
    }
}
