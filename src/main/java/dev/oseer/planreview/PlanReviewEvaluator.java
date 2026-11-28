package dev.oseer.planreview;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure, deterministic evaluator for single-slot plan-review rounds (no I/O, no wall clock).
 *
 * <p>Rules are evaluated strictly top-down:
 * <ol>
 *   <li>Incomplete export &rarr; {@link Status#INCOMPLETE_REVIEW}</li>
 *   <li>Pending dispatch intent without terminal receipt &rarr; {@link Status#HOLD}</li>
 *   <li>No accepted receipt yet &rarr; {@link Status#AWAITING_REVIEW}</li>
 *   <li>More than one distinct valid receipt (conflict) &rarr; {@link Status#INCOMPLETE_REVIEW}</li>
 *   <li>{@code ABSTAIN} &rarr; {@link Status#INCOMPLETE_REVIEW}</li>
 *   <li>Any {@code NEEDS_SPIKE} &rarr; {@link Status#SPIKE_REQUIRED}</li>
 *   <li>Any {@code REJECT} (any severity, including {@code LOW}) or {@code AMEND} with severity
 *       {@code MEDIUM}/{@code HIGH}/{@code CRITICAL} &rarr; {@link Status#RECONCILE_R2} when
 *       explicitly enabled, funded, and {@code currentRound < maxRounds}, else
 *       {@link Status#DISAGREEMENT_REMAINS}</li>
 *   <li>Otherwise ({@code ACCEPT} or {@code AMEND} with {@code LOW}/{@code NONE}) &rarr;
 *       {@link Status#NO_BLOCKERS}</li>
 * </ol>
 */
public final class PlanReviewEvaluator {

    public enum Status {
        AWAITING_REVIEW,
        HOLD,
        INCOMPLETE_REVIEW,
        SPIKE_REQUIRED,
        RECONCILE_R2,
        DISAGREEMENT_REMAINS,
        NO_BLOCKERS
    }

    private static final Set<String> BLOCKING_AMEND_SEVERITIES = Set.of("MEDIUM", "HIGH", "CRITICAL");

    public record Input(
            boolean exportReady,
            boolean pendingIntentWithoutTerminalReceipt,
            List<Map<String, Object>> acceptedReceipts,
            int diagnosticsCount,
            int currentRound,
            int maxRounds,
            boolean r2EnabledAndFunded) {

        public Input {
            acceptedReceipts = acceptedReceipts == null ? List.of() : List.copyOf(acceptedReceipts);
            if (currentRound < 1) throw new IllegalArgumentException("currentRound must be >= 1");
            if (maxRounds < 1) throw new IllegalArgumentException("maxRounds must be >= 1");
        }
    }

    public record Evaluation(
            Status status,
            String reason,
            int coverageNumerator,
            int coverageDenominator,
            int participationNumerator,
            int participationDenominator,
            boolean conflict,
            List<Map<String, Object>> blockers,
            List<Map<String, Object>> advisories,
            Map<String, Object> spikeExperiment,
            int diagnosticsCount) {

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("status", status.name());
            map.put("reason", reason);
            map.put("coverage", Map.of("numerator", (long) coverageNumerator, "denominator", (long) coverageDenominator));
            map.put("participation", Map.of(
                    "numerator", (long) participationNumerator, "denominator", (long) participationDenominator));
            map.put("conflict", conflict);
            map.put("blockers", blockers);
            map.put("advisories", advisories);
            if (spikeExperiment != null) {
                map.put("spike_experiment", spikeExperiment);
            }
            map.put("diagnostics_count", (long) diagnosticsCount);
            return map;
        }
    }

    private PlanReviewEvaluator() {}

    public static Evaluation evaluate(Input input) {
        if (!input.exportReady()) {
            return new Evaluation(Status.INCOMPLETE_REVIEW, "export_incomplete",
                    0, 1, 0, 1, false, List.of(), List.of(), null, input.diagnosticsCount());
        }
        if (input.pendingIntentWithoutTerminalReceipt()) {
            return new Evaluation(Status.HOLD, "intent_without_terminal_receipt",
                    0, 1, 0, 1, false, List.of(), List.of(), null, input.diagnosticsCount());
        }
        List<Map<String, Object>> receipts = input.acceptedReceipts();
        if (receipts.isEmpty()) {
            return new Evaluation(Status.AWAITING_REVIEW, "awaiting_review",
                    0, 1, 0, 1, false, List.of(), List.of(), null, input.diagnosticsCount());
        }
        if (receipts.size() > 1) {
            return new Evaluation(Status.INCOMPLETE_REVIEW, "receipt_conflict",
                    0, 1, 0, 1, true, List.of(), List.of(), null, input.diagnosticsCount());
        }

        Map<String, Object> receipt = receipts.get(0);
        Map<String, Object> payload = payloadOf(receipt);
        String verdict = String.valueOf(payload.get("verdict"));
        String severity = String.valueOf(payload.get("severity"));

        if ("ABSTAIN".equals(verdict)) {
            return new Evaluation(Status.INCOMPLETE_REVIEW, "abstained",
                    1, 1, 0, 1, false, List.of(), List.of(), null, input.diagnosticsCount());
        }

        if ("NEEDS_SPIKE".equals(verdict)) {
            Map<String, Object> experiment = copyExperiment(payload.get("experiment"));
            List<Map<String, Object>> blockers = List.of(summaryItem(payload));
            return new Evaluation(Status.SPIKE_REQUIRED, "needs_spike",
                    1, 1, 1, 1, false, blockers, List.of(), experiment, input.diagnosticsCount());
        }

        boolean isBlocking = "REJECT".equals(verdict)
                || ("AMEND".equals(verdict) && BLOCKING_AMEND_SEVERITIES.contains(severity));
        if (isBlocking) {
            List<Map<String, Object>> blockers = List.of(summaryItem(payload));
            if (input.r2EnabledAndFunded() && input.currentRound() < input.maxRounds()) {
                return new Evaluation(Status.RECONCILE_R2, "blocking_findings_r2_available",
                        1, 1, 1, 1, false, blockers, List.of(), null, input.diagnosticsCount());
            }
            return new Evaluation(Status.DISAGREEMENT_REMAINS, "blocking_findings_terminal",
                    1, 1, 1, 1, false, blockers, List.of(), null, input.diagnosticsCount());
        }

        List<Map<String, Object>> advisories = new ArrayList<>();
        if ("AMEND".equals(verdict)) {
            advisories.add(summaryItem(payload));
        }
        return new Evaluation(Status.NO_BLOCKERS, "no_blockers",
                1, 1, 1, 1, false, List.of(), List.copyOf(advisories), null, input.diagnosticsCount());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> payloadOf(Map<String, Object> receipt) {
        if (receipt.get("payload") instanceof Map<?, ?> nested) {
            return (Map<String, Object>) nested;
        }
        return receipt;
    }

    private static Map<String, Object> summaryItem(Map<String, Object> payload) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("decisionId", payload.get("decisionId"));
        item.put("verdict", payload.get("verdict"));
        item.put("severity", payload.get("severity"));
        item.put("reason", payload.get("reason"));
        if (payload.get("amendment") != null) item.put("amendment", payload.get("amendment"));
        if (payload.get("objection") != null) item.put("objection", payload.get("objection"));
        if (payload.get("experiment") != null) item.put("experiment", payload.get("experiment"));
        item.put("evidenceRefs", payload.getOrDefault("evidenceRefs", List.of()));
        return item;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> copyExperiment(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) return null;
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            copy.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return copy;
    }
}
