package dev.oseer.planreview;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure, deterministic evaluator for single-slot plan-review rounds (no I/O, no wall clock).
 *
 * <p>Callers pass only a sealed export. An unsealed package is refused before this function.
 * Rules then run top-down: unsettled intent is {@link Status#HOLD}; an empty slot is
 * {@link Status#AWAITING_REVIEW}; two receipts or {@code ABSTAIN} or an unrecognized verdict is
 * {@link Status#INCOMPLETE_REVIEW}; {@code NEEDS_SPIKE} is {@link Status#SPIKE_REQUIRED};
 * any {@code REJECT} or a blocking {@code AMEND} is {@link Status#RECONCILE_R2} only when that
 * round is funded and not the last, otherwise {@link Status#DISAGREEMENT_REMAINS};
 * {@code ACCEPT} or a non-blocking {@code AMEND} is {@link Status#NO_BLOCKERS}.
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
            Map<String, Object> coverage = new LinkedHashMap<>();
            coverage.put("numerator", (long) coverageNumerator);
            coverage.put("denominator", (long) coverageDenominator);
            map.put("coverage", coverage);
            Map<String, Object> participation = new LinkedHashMap<>();
            participation.put("numerator", (long) participationNumerator);
            participation.put("denominator", (long) participationDenominator);
            map.put("participation", participation);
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
        return evaluate(input, BLOCKING_AMEND_SEVERITIES);
    }

    public static Evaluation evaluate(Input input, Set<String> blockingAmendSeverities) {
        if (!input.exportReady()) {
            throw new IllegalArgumentException("plan-review evaluate requires a sealed export");
        }
        Set<String> blocking = blockingAmendSeverities == null || blockingAmendSeverities.isEmpty()
                ? BLOCKING_AMEND_SEVERITIES : Set.copyOf(blockingAmendSeverities);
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

        boolean knownVerdict = "ACCEPT".equals(verdict) || "AMEND".equals(verdict) || "REJECT".equals(verdict);
        if (!knownVerdict) {
            return new Evaluation(Status.INCOMPLETE_REVIEW, "unrecognized_verdict",
                    1, 1, 0, 1, false, List.of(), List.of(), null, input.diagnosticsCount());
        }

        boolean isBlocking = "REJECT".equals(verdict)
                || ("AMEND".equals(verdict) && blocking.contains(severity));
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
