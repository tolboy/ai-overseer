package dev.oseer.ledger;

import dev.oseer.core.Maps;
import dev.oseer.core.OseerLog;
import dev.oseer.json.Json;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Aggregates call-level, telemetry, failover, failure, and human-decision metrics across
 * local runs and the home measurement corpus for {@link LedgerReader}.
 */
final class LedgerMetrics {

    private static final OseerLog LOG = OseerLog.of(LedgerMetrics.class);

    private static final Set<String> CONFIGURATION_FAILURES = Set.of(
            "authority_denied",
            "configuration_changed",
            "role_local_api_key_missing",
            "role_local_endpoint_unreachable",
            "role_orca_no_coordinator",
            "role_orca_no_worktree",
            "role_orca_unavailable",
            "role_prompt_undeliverable",
            "role_runner_unimplemented",
            "role_unresolved");

    private long roleRuns;
    private final Map<String, Long> byRole = new LinkedHashMap<>();
    private final Map<String, Long> byProfile = new LinkedHashMap<>();
    private final Map<String, Long> byVendor = new LinkedHashMap<>();
    private final Map<String, Long> byModel = new LinkedHashMap<>();
    private final Map<String, Long> byRequestedModel = new LinkedHashMap<>();
    private final Map<String, SettingMetric> settings = new LinkedHashMap<>();
    private final List<Map<String, Object>> callTrace = new ArrayList<>();
    private final Map<String, Long> byRunner = new LinkedHashMap<>();
    private final Map<String, Long> byOutcome = new LinkedHashMap<>();
    private final DecimalMetric cost = new DecimalMetric();
    private final IntegerMetric inputTokens = new IntegerMetric();
    private final IntegerMetric outputTokens = new IntegerMetric();
    private final IntegerMetric totalTokens = new IntegerMetric();
    private final IntegerMetric durationMillis = new IntegerMetric();
    private long failovers;
    private long failoverRoleRuns;
    private long vendorFailureFailovers;
    private long fixRounds;
    private long fixRoundsUnknown;
    private long baselineFailures;
    private long machineGateFailures;
    private long visualHarnessFailures;
    private long visualRoleFailures;
    private long quotaFailures;
    private long configurationFailures;
    private long humanDecisions;
    private final Map<String, Long> decisionsByOutcome = new LinkedHashMap<>();
    private long humanWaitEvents;
    private final IntegerMetric humanWaitMillis = new IntegerMetric();
    private long ambiguousCoverage;
    private long unchargedAttempts;

    long ambiguousCoverage() { return ambiguousCoverage; }

    List<Map<String, Object>> settingRows() {
        return settings.values().stream().map(SettingMetric::toMap).toList();
    }

    List<Map<String, Object>> callTrace() { return callTrace; }

    void accept(List<Map<String, Object>> events) {
        acceptEvents(events, false);
    }

    void acceptCorpus(List<Map<String, Object>> events) {
        acceptEvents(events, true);
    }

    void acceptEvents(List<Map<String, Object>> events, boolean corpus) {
        long explicitQuotaEvents = events.stream()
                .filter(event -> "role_quota_exhausted".equals(text(event.get("type"))))
                .count();
        quotaFailures += explicitQuotaEvents;
        long fallbackQuotaFailures = 0;
        CoveredCalls covered = CoveredCalls.of(events, corpus);
        Set<String> countedAttempts = new LinkedHashSet<>();
        Map<String, long[]> journaledSwitches = new LinkedHashMap<>();
        Set<String> countedSwitchRoles = new LinkedHashSet<>();
        Set<String> summarizedSwitchRoles = new LinkedHashSet<>();

        for (Map<String, Object> event : events) {
            if ("role_failover".equals(text(event.get("type")))) {
                String invocation = switchIdentity(event);
                if (invocation != null) {
                    long[] counts = journaledSwitches.computeIfAbsent(invocation, ignored -> new long[2]);
                    counts[0]++;
                    if (vendorFailureSwitch(event)) counts[1]++;
                }
            }
        }

        for (Map<String, Object> event : events) {
            if (isJournalCall(event, corpus)) {
                String id = attemptId(event);
                if (id == null || countedAttempts.add(id)) acceptRoleAttempt(event, event, true);
            }
            String type = text(event.get("type"));
            String code = text(event.get("code"));
            if ("role_run".equals(type)) {
                if (corpus) acceptCorpusRoleRun(event, covered);
                else acceptExpandedRoleRun(event, covered);
                String invocation = switchIdentity(event);
                if (invocation == null || summarizedSwitchRoles.add(invocation)) {
                    List<Map<String, Object>> recorded = RoleMeasurements.failovers(event);
                    long transitions = recorded.size();
                    long[] journaled = invocation == null ? null : journaledSwitches.get(invocation);
                    if (transitions > 0) {
                        failovers += Math.max(0, transitions - (journaled == null ? 0 : journaled[0]));
                        if (journaled == null) failoverRoleRuns++;
                    }
                    long failures = recorded.stream().filter(LedgerMetrics::vendorFailureSwitch).count();
                    vendorFailureFailovers += Math.max(0, failures - (journaled == null ? 0 : journaled[1]));
                }
                if ("role_quota_exhausted".equals(code)) fallbackQuotaFailures++;
                if (isConfigurationFailure(code)) configurationFailures++;
                if ("visual_qa".equals(text(event.get("role"))) && Boolean.FALSE.equals(event.get("ok"))) {
                    visualRoleFailures++;
                }
            } else if (!"vendor_attempt".equals(type)
                    && (isConfigurationFailure(type) || isConfigurationFailure(code))) {
                if (!"task_run".equals(type)) configurationFailures++;
            }

            if ("baseline_gate".equals(type) && Boolean.FALSE.equals(event.get("ok"))) baselineFailures++;
            if ("machine_gate".equals(type) && Boolean.FALSE.equals(event.get("ok"))) machineGateFailures++;
            if ("visual_qa".equals(type) && Boolean.FALSE.equals(event.get("ok"))) visualHarnessFailures++;
            if ("task_run".equals(type)) acceptTaskRun(event);
            if ("role_failover".equals(type)) {
                failovers++;
                String invocation = switchIdentity(event);
                if (invocation == null || countedSwitchRoles.add(invocation)) failoverRoleRuns++;
                if (vendorFailureSwitch(event)) vendorFailureFailovers++;
            }
            acceptHumanEvent(event, type);
        }
        if (explicitQuotaEvents == 0) quotaFailures += fallbackQuotaFailures;
    }

    void markAmbiguous(Map<String, Object> summary) {
        if (ambiguousCoverage == 0) return;
        summary.put("ambiguous_coverage", ambiguousCoverage);
        summary.put("incomplete", true);
        withholdExactSpend(summary);
    }

    @SuppressWarnings("unchecked")
    static void withholdExactSpend(Map<String, Object> summary) {
        Object metrics = summary.get("metrics");
        if (!(metrics instanceof Map<?, ?> metricsMap)) return;
        Object telemetry = metricsMap.get("telemetry");
        if (!(telemetry instanceof Map<?, ?> telemetryMap)) return;
        Object costMap = telemetryMap.get("cost_usd");
        if (costMap instanceof Map<?, ?>) {
            ((Map<String, Object>) costMap).put("total", null);
        }
    }

    Map<String, Object> toMap() {
        Map<String, Object> role = new LinkedHashMap<>();
        role.put("total", roleRuns);
        role.put("uncharged_attempts", unchargedAttempts);
        role.put("by_role", byRole);
        role.put("by_profile", byProfile);
        role.put("by_vendor", byVendor);
        role.put("by_model", byModel);
        role.put("by_requested_model", byRequestedModel);
        role.put("by_runner", byRunner);
        role.put("by_outcome", byOutcome);

        Map<String, Object> tokens = new LinkedHashMap<>();
        tokens.put("input", inputTokens.toMap());
        tokens.put("output", outputTokens.toMap());
        tokens.put("total", totalTokens.toMap());

        Map<String, Object> telemetry = new LinkedHashMap<>();
        telemetry.put("cost_usd", cost.toMap());
        telemetry.put("tokens", tokens);
        telemetry.put("duration_millis", durationMillis.toMapWithPercentiles());

        Map<String, Object> iterations = new LinkedHashMap<>();
        iterations.put("failovers", failovers);
        iterations.put("failover_role_runs", failoverRoleRuns);
        iterations.put("vendor_failure_failovers", vendorFailureFailovers);
        iterations.put("fix_rounds", fixRounds);
        iterations.put("fix_rounds_unknown_runs", fixRoundsUnknown);

        Map<String, Object> failures = new LinkedHashMap<>();
        failures.put("baseline", baselineFailures);
        failures.put("machine_gate", machineGateFailures);
        failures.put("visual_qa", visualHarnessFailures + visualRoleFailures);
        failures.put("visual_harness", visualHarnessFailures);
        failures.put("visual_role", visualRoleFailures);
        failures.put("quota", quotaFailures);
        failures.put("configuration", configurationFailures);

        Map<String, Object> human = new LinkedHashMap<>();
        human.put("decisions", humanDecisions);
        human.put("by_decision", decisionsByOutcome);
        human.put("wait_events", humanWaitEvents);
        human.put("wait_millis", humanWaitMillis.toMapWithPercentiles());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("schema_version", 1L);
        result.put("role_runs", role);
        result.put("telemetry", telemetry);
        result.put("iterations", iterations);
        result.put("failures", failures);
        result.put("human", human);
        return result;
    }

    private void acceptCorpusRoleRun(Map<String, Object> event, CoveredCalls covered) {
        if (shouldExpandHistoricalRoleRun(event)) {
            acceptExpandedRoleRun(event, covered);
            return;
        }
        if (accountingUnitUnknown(event, covered)) acceptUnknownAccounting();
    }

    private void acceptExpandedRoleRun(Map<String, Object> event, CoveredCalls covered) {
        if (event.get("vendor_attempts") instanceof List<?> attempts && !attempts.isEmpty()) {
            boolean flagged = false;
            for (int index = 0; index < attempts.size(); index++) {
                Map<String, Object> attempt = Maps.copyMap(attempts.get(index));
                if (covered.coversAttempt(attempt)) continue;
                if (covered.ambiguousWith(attempt, event)) {
                    if (!flagged) {
                        ambiguousCoverage++;
                        flagged = true;
                    }
                    acceptUnknownAccounting();
                    continue;
                }
                acceptRoleAttempt(event, attempt, index == attempts.size() - 1);
            }
        } else if (!covered.coversAttempt(event) && !covered.ambiguousWith(event, event)) {
            acceptRoleAttempt(event, event, true);
        } else if (!covered.coversAttempt(event)) {
            ambiguousCoverage++;
            acceptUnknownAccounting();
        }
    }

    private void acceptUnknownAccounting() {
        cost.accept(null);
        durationMillis.accept(null);
        inputTokens.accept(null);
        outputTokens.accept(null);
        totalTokens.accept(null);
    }

    private void acceptRoleAttempt(Map<String, Object> roleRun, Map<String, Object> attempt, boolean finalAttempt) {
        if (Boolean.FALSE.equals(inherited(attempt, roleRun, "budget_charged", finalAttempt))) {
            unchargedAttempts++;
            return;
        }
        roleRuns++;
        increment(byRole, dimension(inherited(attempt, roleRun, "role", true)));
        increment(byProfile, dimension(inherited(attempt, roleRun, "profile", finalAttempt)));
        increment(byVendor, dimension(inherited(attempt, roleRun, "vendor", finalAttempt)));
        increment(byModel, dimension(model(attempt, roleRun, finalAttempt)));
        Object requested = RoleMeasurements.requestedModel(attempt);
        if (requested == null && finalAttempt) requested = RoleMeasurements.requestedModel(roleRun);
        increment(byRequestedModel, dimension(requested));
        increment(byRunner, dimension(inherited(attempt, roleRun, "runner", finalAttempt)));
        Object outcome = inherited(attempt, roleRun, "code", finalAttempt);
        Object okBody = inherited(attempt, roleRun, "ok", finalAttempt);
        if (outcome == null && okBody instanceof Boolean ok) outcome = ok ? "passed" : "failed";
        increment(byOutcome, dimension(outcome));

        Object measuredCost = inherited(attempt, roleRun, "cost_usd", finalAttempt);
        cost.accept(measuredCost);
        Object duration = Maps.firstNonNull(attempt, "duration_millis", "duration_ms");
        if (duration == null && finalAttempt) duration = Maps.firstNonNull(roleRun, "duration_millis", "duration_ms");
        durationMillis.accept(duration);

        Object tokenBody = attempt.get("tokens");
        if (tokenBody == null && finalAttempt) tokenBody = roleRun.get("tokens");
        Map<String, Object> tokens = Maps.copyMap(tokenBody);
        inputTokens.accept(Maps.firstNonNull(tokens, "input", "input_tokens", "inputTokens"));
        outputTokens.accept(Maps.firstNonNull(tokens, "output", "output_tokens", "outputTokens"));
        totalTokens.accept(Maps.firstNonNull(tokens, "total", "total_tokens", "totalTokens"));

        Map<String, Object> context = new LinkedHashMap<>();
        context.put("vendor", inherited(attempt, roleRun, "vendor", finalAttempt));
        context.put("model_requested", requested);
        context.put("model_reported", model(attempt, roleRun, finalAttempt));
        context.put("effort_requested", inherited(attempt, roleRun, "effort_requested", finalAttempt));
        context.put("runner", inherited(attempt, roleRun, "runner", finalAttempt));
        context.replaceAll((key, value) -> value instanceof String ? value : null);

        SettingMetric setting = settings.computeIfAbsent(Json.write(context), ignored -> new SettingMetric(context));
        setting.calls++;
        if (Boolean.FALSE.equals(okBody)) setting.failed++;
        setting.cost.accept(measuredCost);
        setting.duration.accept(duration);

        Map<String, Object> call = new LinkedHashMap<>(context);
        for (String key : List.of("vendor_attempt_id", "role_invocation_id", "workflow_run_id",
                "role", "stage", "profile", "code")) {
            Object value = inherited(attempt, roleRun, key, finalAttempt);
            call.put(key, value instanceof String ? value : null);
        }
        call.put("ok", okBody instanceof Boolean ? okBody : null);
        call.put("cost_usd", nonnegativeNumber(measuredCost));
        call.put("duration_millis", nonnegativeNumber(duration));
        Object launchBody = inherited(attempt, roleRun, "launch", finalAttempt);
        if (launchBody instanceof Map<?, ?> launch && launch.get("effective") instanceof Map<?, ?> effective) {
            Map<String, Object> options = new LinkedHashMap<>();
            for (String key : List.of("model", "effort", "agent")) {
                if (effective.get(key) instanceof String value) options.put(key, value);
            }
            call.put("launch_effective", options);
            if (launch.get("status") instanceof String status) call.put("launch_status", status);
        }
        callTrace.add(call);
    }

    private void acceptTaskRun(Map<String, Object> event) {
        Object attempts = event.get("attempts_used");
        if (attempts instanceof Number number && number.longValue() >= 0) {
            fixRounds += number.longValue();
        } else {
            fixRoundsUnknown++;
        }
    }

    private void acceptHumanEvent(Map<String, Object> event, String type) {
        boolean humanType = type != null && (type.startsWith("human_") || type.startsWith("approval_"));
        String decision = firstText(event, "human_decision", "decision", "approval");
        if (decision == null && humanType) decision = firstText(event, "outcome");
        boolean decisionEvent = "human_decision".equals(type) || "approval_decision".equals(type)
                || event.get("human_decision") != null;
        if (decisionEvent) {
            humanDecisions++;
            increment(decisionsByOutcome, dimension(decision));
        }
        Object wait = Maps.firstNonNull(event, "human_wait_millis", "wait_millis", "wait_ms");
        if (wait == null) wait = elapsedBetween(event);
        boolean waitEvent = event.get("human_wait_millis") != null
                || (humanType && (type.contains("wait") || (decisionEvent && wait != null)));
        if (waitEvent) {
            humanWaitEvents++;
            humanWaitMillis.accept(wait);
        }
    }

    private static final class SettingMetric {
        private final Map<String, Object> context;
        private long calls, failed;
        private final DecimalMetric cost = new DecimalMetric();
        private final IntegerMetric duration = new IntegerMetric();

        SettingMetric(Map<String, Object> context) { this.context = context; }

        Map<String, Object> toMap() {
            Map<String, Object> row = new LinkedHashMap<>(context);
            row.put("calls", calls);
            row.put("failed_calls", failed);
            row.put("cost_usd", cost.toMap());
            row.put("duration_millis", duration.toMapWithPercentiles());
            return row;
        }
    }

    private static final class DecimalMetric {
        private long known;
        private long unknown;
        private double total;

        void accept(Object value) {
            if (value instanceof Number number && Double.isFinite(number.doubleValue()) && number.doubleValue() >= 0) {
                known++;
                total += number.doubleValue();
            } else {
                unknown++;
            }
        }

        Map<String, Object> toMap() {
            Map<String, Object> result = counts(known, unknown);
            result.put("total", known == 0 ? null : total);
            return result;
        }
    }

    private static final class IntegerMetric {
        private long known;
        private long unknown;
        private long total;
        private final List<Long> samples = new ArrayList<>();

        void accept(Object value) {
            if (value instanceof Number number && number.longValue() >= 0) {
                known++;
                total += number.longValue();
                samples.add(number.longValue());
            } else {
                unknown++;
            }
        }

        Map<String, Object> toMap() {
            Map<String, Object> result = counts(known, unknown);
            result.put("total", known == 0 ? null : total);
            return result;
        }

        Map<String, Object> toMapWithPercentiles() {
            Map<String, Object> result = toMap();
            result.put("p50", percentile(50));
            result.put("p95", percentile(95));
            return result;
        }

        private Long percentile(int percentage) {
            if (samples.isEmpty()) return null;
            List<Long> sorted = samples.stream().sorted().toList();
            int rank = Math.max(1, (int) Math.ceil(percentage / 100.0 * sorted.size()));
            return sorted.get(rank - 1);
        }
    }

    private record CoveredCalls(Set<String> attemptIds, List<JournalCall> journal) {
        private record JournalCall(String instance, String operator, String attemptId) {}

        static CoveredCalls of(List<Map<String, Object>> events, boolean corpus) {
            Set<String> attemptIds = new LinkedHashSet<>();
            List<JournalCall> journal = new ArrayList<>();
            for (Map<String, Object> event : events) {
                if (!isJournalCall(event, corpus)) continue;
                String instance = nonBlank(text(event.get("run_instance_id")));
                String operator = nonBlank(firstText(event, "operator_run_id", "run_id"));
                String attempt = attemptId(event);
                if (attempt != null) attemptIds.add(attempt);
                journal.add(new JournalCall(instance, operator, attempt));
            }
            return new CoveredCalls(attemptIds, List.copyOf(journal));
        }

        boolean coversAttempt(Map<String, Object> row) {
            String id = attemptId(row);
            return id != null && attemptIds.contains(id);
        }

        boolean ambiguousWith(Map<String, Object> attempt, Map<String, Object> roleRun) {
            if (journal.isEmpty() || coversAttempt(attempt)) return false;
            for (JournalCall call : journal) {
                if (!distinctFrom(attempt, roleRun, call)) return true;
            }
            return false;
        }

        private static boolean distinctFrom(Map<String, Object> attempt, Map<String, Object> roleRun,
                                            JournalCall call) {
            String nestedId = attemptId(attempt);
            if (nestedId != null && call.attemptId != null) return !nestedId.equals(call.attemptId);
            String nestedInstance = firstNonBlank(text(attempt.get("run_instance_id")),
                    text(roleRun.get("run_instance_id")));
            if (nestedInstance != null && call.instance != null) return !nestedInstance.equals(call.instance);
            String nestedOperator = firstNonBlank(
                    firstText(attempt, "operator_run_id", "run_id"),
                    firstText(roleRun, "operator_run_id", "run_id"));
            return nestedOperator != null && call.operator != null && !nestedOperator.equals(call.operator);
        }
    }

    static Map<String, Object> counts(long known, long unknown) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("known_count", known);
        result.put("unknown_count", unknown);
        return result;
    }

    static void increment(Map<String, Long> counts, String key) {
        counts.merge(key, 1L, Long::sum);
    }

    static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static Object nonnegativeNumber(Object value) {
        return value instanceof Number n && Double.isFinite(n.doubleValue()) && n.doubleValue() >= 0 ? value : null;
    }

    private static Object inherited(Map<String, Object> attempt, Map<String, Object> roleRun,
                                    String name, boolean inheritFinal) {
        Object value = attempt.get(name);
        return value != null || !inheritFinal ? value : roleRun.get(name);
    }

    private static Object model(Map<String, Object> attempt, Map<String, Object> roleRun, boolean finalAttempt) {
        Object reported = RoleMeasurements.reportedModel(attempt);
        if (reported == null && finalAttempt && attemptId(attempt) == null) {
            reported = RoleMeasurements.reportedModel(roleRun);
        }
        return reported;
    }

    private static String firstText(Map<String, Object> map, String... names) {
        Object value = Maps.firstNonNull(map, names);
        return value == null ? null : String.valueOf(value);
    }

    private static Long elapsedBetween(Map<String, Object> event) {
        String start = firstText(event, "requested_at", "started_at");
        String end = firstText(event, "decided_at", "completed_at");
        if (start == null || end == null) return null;
        try {
            long millis = Duration.between(Instant.parse(start), Instant.parse(end)).toMillis();
            return millis < 0 ? null : millis;
        } catch (DateTimeParseException invalid) {
            LOG.debug("Ignoring unparseable human-wait timestamps", invalid);
            return null;
        }
    }

    private static boolean isConfigurationFailure(String code) {
        if (code == null) return false;
        return CONFIGURATION_FAILURES.contains(code)
                || code.startsWith("config_")
                || code.startsWith("configuration_")
                || code.startsWith("role_orca_");
    }

    private static String dimension(Object value) {
        String text = text(value);
        return text == null || text.isBlank() ? "<unknown>" : text;
    }

    private static boolean countsAsNewCall(Map<String, Object> event) {
        return event.get("accounting") instanceof Map<?, ?> accounting
                && Boolean.TRUE.equals(accounting.get("counts_as_new_calls"));
    }

    private static boolean isJournalCall(Map<String, Object> event, boolean corpus) {
        return corpus ? countsAsNewCall(event) : "vendor_attempt".equals(event.get("type"));
    }

    private static boolean vendorFailureSwitch(Map<String, Object> event) {
        String cause = nonBlank(text(event.get("cause")));
        return cause != null && !"role_quota_exhausted".equals(cause);
    }

    private static String switchIdentity(Map<String, Object> event) {
        String invocation = nonBlank(text(event.get("role_invocation_id")));
        if (invocation != null) return "invocation:" + invocation;
        String run = firstNonBlank(text(event.get("run_instance_id")), text(event.get("run_id")));
        String role = nonBlank(text(event.get("role")));
        return run == null || role == null ? null : "run:" + run + ":" + role + ":" + event.get("stage");
    }

    private static boolean hasRecordedAttempts(Map<String, Object> event) {
        return event.get("vendor_attempts") instanceof List<?> attempts && !attempts.isEmpty();
    }

    private static boolean shouldExpandHistoricalRoleRun(Map<String, Object> event) {
        return !countsAsNewCall(event) && hasRecordedAttempts(event);
    }

    private static boolean accountingUnitUnknown(Map<String, Object> event, CoveredCalls covered) {
        return !countsAsNewCall(event) && !covered.coversAttempt(event) && !hasRecordedAttempts(event);
    }

    private static String attemptId(Map<String, Object> row) {
        return nonBlank(firstText(row, "vendor_attempt_id"));
    }

    private static String nonBlank(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String firstNonBlank(String... values) {
        if (values == null) return null;
        for (String value : values) {
            String text = nonBlank(value);
            if (text != null) return text;
        }
        return null;
    }
}
