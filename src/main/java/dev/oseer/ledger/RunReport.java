package dev.oseer.ledger;

import dev.oseer.config.ContractRef;
import dev.oseer.config.OverseerTree;
import dev.oseer.config.Profile;
import dev.oseer.config.Workflow;
import dev.oseer.core.Maps;
import dev.oseer.core.OseerLog;
import dev.oseer.core.Platform;
import dev.oseer.core.Preconditions;
import dev.oseer.gate.CheckDiagnostics;
import dev.oseer.git.GitRepository;
import dev.oseer.json.Json;
import dev.oseer.process.ProcessRunner;
import dev.oseer.yaml.Yaml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * One run, assembled: what was asked, which vendor answered, what it cost, what the machine
 * measured, what a human decided. Delegates terminal rendering to {@link RunReportRenderer}.
 */
public final class RunReport {

    private static final OseerLog LOG = OseerLog.of(RunReport.class);
    public static final long SCHEMA_VERSION = 1L;

    private final ProcessRunner processes;

    public RunReport() { this(new ProcessRunner()); }

    public RunReport(ProcessRunner processes) {
        this.processes = Preconditions.requireNonNull(processes, "processes");
    }

    public Map<String, Object> of(Path projectRoot, String runId) throws IOException {
        Path runs = projectRoot.resolve(".oseer/runs");
        Path directory = runs.resolve(runId);
        if (!Files.isDirectory(directory)) {
            throw new IOException("no run '" + runId + "' under " + runs);
        }
        Map<String, Object> summary = readJson(directory.resolve("task-run.json"));

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("schema_version", SCHEMA_VERSION);
        report.put("run_id", runId);
        report.put("project", projectRoot.toString());
        report.put("task_id", summary.get("task_id"));
        report.put("risk", summary.get("risk"));
        report.put("ok", summary.get("ok"));
        report.put("reason", summary.get("reason"));
        report.put("next_action", summary.get("next_action"));
        report.put("dry_run", summary.get("dry_run"));
        report.put("diff_base_commit", summary.get("diff_base_commit"));
        report.put("contract_sha256", summary.get("contract_sha256"));
        report.put("goal", goalOf(projectRoot, summary));
        report.put("workflow", summary.get("workflow"));
        report.put("skipped_stages", summary.get("skipped_stages"));
        report.put("candidate_review_passed", summary.get("candidate_review_passed"));
        report.put("workflow_incomplete", summary.get("workflow_incomplete"));
        report.put("pending_stages", summary.get("pending_stages"));
        report.put("open_blocking_findings", summary.get("open_blocking_findings"));
        report.put("review_coverage", summary.get("review_coverage"));
        report.put("finding_history", summary.get("finding_history"));
        if (summary.get("acceptance_evidence") != null) {
            report.put("acceptance_evidence", summary.get("acceptance_evidence"));
        }
        if (summary.get("unverified_findings") != null) {
            report.put("unverified_findings", summary.get("unverified_findings"));
        }
        for (String key : List.of("finding_protocol_failure", "last_repair_receipt",
                "severity_downgraded_without_change", "nonactionable_blocking_ids")) {
            report.put(key, summary.get(key));
        }
        report.put("repair_made_no_progress", summary.get("repair_made_no_progress"));
        report.put("budget_plan", summary.get("budget_plan"));
        report.put("budget_reserve", summary.get("budget_reserve"));
        report.put("budget_limit_hit", summary.get("budget_limit_hit"));
        report.put("safe_next_step", summary.get("safe_next_step"));
        report.put("next_step", summary.get("next_step"));
        report.put("contract_gap_waiver", summary.get("contract_gap_waiver"));
        report.put("reused_judgements", summary.get("reused_judgements"));
        report.put("reuse_declined", summary.get("reuse_declined"));
        report.put("reuse_declined_by_stage", summary.get("reuse_declined_by_stage"));
        report.put("contract_change_budget_only", summary.get("contract_change_budget_only"));
        report.put("baseline", baseline(summary));

        List<Map<String, Object>> stages = stages(runs, runId, summary);
        report.put("stages", stages);
        report.put("vendors", vendors(stages));
        report.put("failovers", failovers(stages));
        report.put("role_failovers", roleFailovers(stages));
        List<Map<String, Object>> blocked = blockedFailovers(stages);
        if (blocked.isEmpty() && summary.get("failover_blocked") instanceof List<?>) {
            report.put("failover_blocked", summary.get("failover_blocked"));
        } else if (!blocked.isEmpty()) {
            report.put("failover_blocked", blocked);
        }
        report.put("visual", visual(stages));

        List<String> changed = changedFiles(projectRoot, summary.get("diff_base_commit"));
        report.put("changed_files", List.copyOf(OverseerTree.sourcePaths(new LinkedHashSet<>(changed))));
        report.put("contract_files", changed.stream()
                .filter(path -> path.equals(OverseerTree.DIRECTORY)
                        || path.startsWith(OverseerTree.DIRECTORY + "/"))
                .toList());
        report.put("decision", readOptionalJson(directory.resolve("decision.json")));
        report.put("totals", totals(summary, stages));
        return report;
    }

    /** The same facts, for a terminal. Anything the vendor did not report reads as {@code ?}. */
    public static String render(Map<String, Object> report) {
        return RunReportRenderer.render(report);
    }

    // -------------------------------------------------------------------------- stages

    private List<Map<String, Object>> stages(Path runs, String runId, Map<String, Object> summary)
            throws IOException {
        List<Map<String, Object>> stages = new ArrayList<>();
        for (Map<String, Object> step : Maps.mapListOf(summary.get("steps"))) {
            String label = text(step.get("step"));
            long attempt = Maps.longOf(step.get("attempt"), 0L);
            boolean visualRole = "visual_qa".equals(label) && step.get("profile") != null;

            Map<String, Object> stage = new LinkedHashMap<>();
            stage.put("step", label);
            stage.put("attempt", attempt);
            stage.put("ok", step.get("ok"));
            stage.put("code", step.get("code"));
            if (Boolean.TRUE.equals(step.get("dry_run"))) stage.put("dry_run", true);

            Path detail;
            if (step.containsKey("evidence_dir")) {
                detail = recordedStageReport(runs, runId, step, label, visualRole);
            } else {
                detail = detailFile(runs, runId, label, text(step.get("stage")), attempt, visualRole);
                if (detail == null && step.get("report") != null) {
                    Path referenced = Path.of(String.valueOf(step.get("report")));
                    if (Files.isRegularFile(referenced)) detail = referenced;
                }
            }
            Map<String, Object> body = detail == null ? Map.of() : readOptionalJson(detail);
            if (body == null) body = Map.of();

            if (step.get("profile") != null || body.get("vendor") != null) {
                populateRoleStage(stage, step, body, label, visualRole);
            } else if ("gates".equals(label) || "baseline".equals(label)) {
                populateGateStage(stage, step, body, label);
            } else {
                stage.put("kind", "visual_harness");
                stage.put("url", body.get("url"));
                stage.put("scenarios", scenarioSummaries(body));
                stage.put("screenshots", body.get("image_evidence"));
                stage.put("report", step.get("report"));
            }
            stages.add(stage);
        }
        addCheckDiagnostics(stages);
        return stages;
    }

    private static void populateRoleStage(Map<String, Object> stage, Map<String, Object> step,
                                          Map<String, Object> body, String label, boolean visualRole) {
        stage.put("kind", "role");
        stage.put("role", body.getOrDefault("role", visualRole ? "visual_qa" : label));
        stage.put("profile", step.getOrDefault("profile", body.get("profile")));
        stage.put("vendor", step.getOrDefault("vendor", body.get("vendor")));
        stage.put("model", RoleMeasurements.reportedModel(body));
        stage.put("model_requested", RoleMeasurements.requestedModel(body));
        stage.put("model_reported", RoleMeasurements.reportedModel(body));
        stage.put("runner", body.get("runner"));
        stage.put("read_only", body.get("read_only"));
        stage.put("duration_millis", body.get("duration_millis"));
        stage.put("cost_usd", first(step.get("cost_usd"), body.get("cost_usd")));
        stage.put("num_turns", body.get("num_turns"));
        stage.put("tokens", body.get("tokens"));
        stage.put("vendor_attempts", step.getOrDefault("vendor_attempts", body.get("vendor_attempts")));
        stage.put("failed_over_from", step.get("failed_over_from"));
        Object recordedFailovers = first(step.get("role_failovers"), body.get("role_failovers"));
        if (recordedFailovers != null) stage.put("role_failovers", recordedFailovers);
        Object blocked = first(step.get("failover_blocked"), body.get("failover_blocked"));
        if (blocked != null) stage.put("failover_blocked", blocked);
        if (step.get("failover_notice") != null) stage.put("failover_notice", step.get("failover_notice"));
        stage.put("artifact_path", step.getOrDefault("artifact_path", body.get("artifact_path")));
        stage.put("rejected_profiles", step.get("rejected_profiles"));
    }

    private static void populateGateStage(Map<String, Object> stage, Map<String, Object> step,
                                          Map<String, Object> body, String label) {
        stage.put("kind", "machine_gates");
        stage.put("phase", body.getOrDefault("phase", "baseline".equals(label) ? "baseline" : "acceptance"));
        if (step.get("reused") != null) stage.put("reused", step.get("reused"));
        if (step.get("reused_from") != null) stage.put("reused_from", step.get("reused_from"));
        stage.put("commands", body.get("commands"));
        if (body.get("environment_command") != null) {
            stage.put("environment_command", body.get("environment_command"));
        }
        stage.put("changed_paths", body.get("changed_paths"));
        stage.put("violations", body.get("violations"));
        stage.put("report", step.get("report"));
    }

    private static void addCheckDiagnostics(List<Map<String, Object>> stages) {
        List<Map<String, Object>> baseline = new ArrayList<>();
        for (Map<String, Object> stage : stages) {
            if (!"baseline".equals(stage.get("phase")) || !(stage.get("commands") instanceof List<?> commands)) continue;
            for (Object item : commands) {
                if (item instanceof Map<?, ?> command) baseline.add(CheckDiagnostics.observation(command, stage));
            }
        }
        for (Map<String, Object> stage : stages) {
            if (!List.of("baseline", "acceptance").contains(String.valueOf(stage.get("phase")))
                    || !(stage.get("commands") instanceof List<?> commands)) continue;
            List<Object> annotated = new ArrayList<>();
            for (Object item : commands) {
                if (!(item instanceof Map<?, ?> raw)) {
                    annotated.add(item);
                    continue;
                }
                Map<String, Object> observation = CheckDiagnostics.observation(raw, stage);
                CheckDiagnostics.attribute(observation, baseline, "baseline".equals(stage.get("phase")));
                Map<String, Object> command = Maps.copyMap(raw);
                for (String key : List.of("attribution", "failed_tests", "new_failed_tests",
                        "pre_existing_failed_tests")) {
                    if (observation.containsKey(key)) command.put(key, observation.get(key));
                }
                annotated.add(command);
            }
            stage.put("commands", annotated);
        }
    }

    private static Path recordedStageReport(Path runs, String runId, Map<String, Object> step,
                                            String label, boolean visualRole) {
        if (!(step.get("evidence_dir") instanceof String directory)
                || !directory.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,79}")
                || (!(step.get("reused_from") instanceof String) && !directory.startsWith(runId + "--"))
                || !(step.get("report") instanceof String report)) {
            return null;
        }
        String normalized = Platform.normalizeSeparators(report);
        String name = normalized.substring(normalized.lastIndexOf('/') + 1);
        boolean expected = switch (label) {
            case "gates" -> "machine-gate.json".equals(name);
            case "visual_qa" -> visualRole ? roleReportName(label, name) : "visual-qa.json".equals(name);
            default -> Profile.ROLES.contains(label) && roleReportName(label, name);
        };
        if (!expected) return null;
        Path parent = runs.resolve(directory);
        Path candidate = parent.resolve(name);
        return Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)
                && Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS) ? candidate : null;
    }

    private static boolean roleReportName(String role, String file) {
        return file.matches("role-" + Pattern.quote(role)
                + "(?:\\.attempt-[1-9][0-9]*|-dryrun|-context-refused)?\\.json");
    }

    private static Path detailFile(Path runs, String runId, String label, String stageName,
                                   long attempt, boolean visualRole) {
        String file = switch (label) {
            case "gates" -> "machine-gate.json";
            case "baseline" -> "baseline-gate.json";
            case "visual_qa" -> visualRole ? "role-visual_qa.json" : "visual-qa.json";
            default -> "role-" + label + ".json";
        };
        List<String> directories = new ArrayList<>();
        if (stageName != null && !stageName.isBlank()) {
            directories.add(runId + "--" + Workflow.slug(stageName) + "-" + attempt);
        }
        directories.add(switch (label) {
            case "gates" -> runId + "--gates-" + attempt;
            case "baseline" -> runId + "--baseline-" + attempt;
            case "visual_qa" -> runId + "--" + (visualRole ? "visual-role-" : "visual-qa-") + attempt;
            default -> runId + "--" + label + "-" + attempt;
        });
        for (String directory : directories) {
            Path candidate = runs.resolve(directory).resolve(file);
            if (Files.isRegularFile(candidate)) return candidate;
        }
        return null;
    }

    private static Map<String, Object> baseline(Map<String, Object> summary) {
        Map<String, Object> baseline = new LinkedHashMap<>();
        baseline.put("configured", summary.get("baseline_required"));
        baseline.put("commands", summary.get("baseline_commands"));
        baseline.put("passed", summary.get("baseline_ok"));
        baseline.put("code", summary.get("baseline_code"));
        baseline.put("report", summary.get("baseline_report"));
        baseline.put("report_sha256", summary.get("baseline_report_sha256"));
        baseline.put("reused_from", summary.get("baseline_reused_from"));
        baseline.put("reuse_declined", summary.get("baseline_reuse_declined"));
        return baseline;
    }

    private static List<Map<String, Object>> scenarioSummaries(Map<String, Object> body) {
        Map<String, Object> adapter = Maps.copyMapOrNull(body.get("adapter"));
        if (adapter == null) return List.of();
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> scenario : Maps.mapListOf(adapter.get("scenarios"))) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("scenario", scenario.get("raw"));
            one.put("ok", scenario.get("ok"));
            one.put("why", scenario.get("why"));
            one.put("screenshot", scenario.get("screenshot"));
            one.put("steps", stepEvidence(scenario.get("steps")));
            one.put("a11y", a11yNames(scenario.get("a11y")));
            result.add(one);
        }
        return result;
    }

    private static List<Map<String, Object>> stepEvidence(Object raw) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> step : Maps.mapListOf(raw)) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("matcher", step.get("matcher"));
            one.put("assertion", step.get("assertion"));
            one.put("ok", step.get("ok"));
            if (step.get("screenshot_after") != null) one.put("screenshot_after", step.get("screenshot_after"));
            if (step.get("why") != null) one.put("why", step.get("why"));
            result.add(one);
        }
        return result;
    }

    private static List<Map<String, Object>> a11yNames(Object raw) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> node : Maps.mapListOf(raw)) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("role", node.get("role"));
            Object name = node.get("name");
            one.put("name", name instanceof String text ? text : "");
            if (Boolean.TRUE.equals(node.get("focused"))) one.put("focused", true);
            if (Boolean.TRUE.equals(node.get("ignored"))) one.put("ignored", true);
            if (node.get("box") instanceof Map<?, ?>) one.put("box", node.get("box"));
            result.add(one);
            if (result.size() >= 24) break;
        }
        return result;
    }

    // -------------------------------------------------------------------------- rollups

    private static List<Map<String, Object>> vendors(List<Map<String, Object>> stages) {
        Map<String, Map<String, Object>> byKey = new LinkedHashMap<>();
        for (Map<String, Object> stage : stages) {
            if (!"role".equals(stage.get("kind"))) continue;
            for (Map<String, Object> call : callsOf(stage)) {
                String vendor = dimension(call.get("vendor"));
                String model = dimension(RoleMeasurements.reportedModel(call));
                Map<String, Object> row = byKey.computeIfAbsent(vendor + "\u0000" + model, ignored -> {
                    Map<String, Object> fresh = new LinkedHashMap<>();
                    fresh.put("vendor", vendor);
                    fresh.put("model", model);
                    fresh.put("calls", 0L);
                    fresh.put("failed_calls", 0L);
                    fresh.put("cost_usd", 0.0d);
                    fresh.put("cost_unknown_calls", 0L);
                    fresh.put("duration_millis", 0L);
                    fresh.put("duration_unknown_calls", 0L);
                    fresh.put("input_tokens", 0L);
                    fresh.put("output_tokens", 0L);
                    fresh.put("total_tokens", 0L);
                    fresh.put("tokens_unknown_calls", 0L);
                    fresh.put("input_tokens_unknown_calls", 0L);
                    fresh.put("output_tokens_unknown_calls", 0L);
                    fresh.put("total_tokens_unknown_calls", 0L);
                    return fresh;
                });
                row.put("calls", Maps.longOf(row.get("calls"), 0L) + 1);
                if (Boolean.FALSE.equals(call.get("ok"))) {
                    row.put("failed_calls", Maps.longOf(row.get("failed_calls"), 0L) + 1);
                }
                accumulate(row, "cost_usd", "cost_unknown_calls", call.get("cost_usd"));
                accumulateLong(row, "duration_millis", "duration_unknown_calls", call.get("duration_millis"));
                Map<String, Object> tokens = Maps.copyMap(call.get("tokens"));
                boolean input = accumulateLong(row, "input_tokens", "input_tokens_unknown_calls", token(tokens, "input"));
                boolean output = accumulateLong(row, "output_tokens", "output_tokens_unknown_calls", token(tokens, "output"));
                boolean total = accumulateLong(row, "total_tokens", "total_tokens_unknown_calls", token(tokens, "total"));
                if (!input || !output || !total) {
                    row.put("tokens_unknown_calls", Maps.longOf(row.get("tokens_unknown_calls"), 0L) + 1);
                }
            }
        }
        for (Map<String, Object> row : byKey.values()) {
            long calls = Maps.longOf(row.get("calls"), 0L);
            if (Maps.longOf(row.get("cost_unknown_calls"), 0L) == calls) row.put("cost_usd", null);
            if (Maps.longOf(row.get("duration_unknown_calls"), 0L) == calls) row.put("duration_millis", null);
            for (String field : List.of("input_tokens", "output_tokens", "total_tokens")) {
                if (Maps.longOf(row.get(field + "_unknown_calls"), 0L) == calls) row.put(field, null);
            }
        }
        return List.copyOf(byKey.values());
    }

    private static List<Map<String, Object>> callsOf(Map<String, Object> stage) {
        List<Map<String, Object>> calls = Maps.mapListOf(stage.get("vendor_attempts"));
        if (!calls.isEmpty()) {
            for (int index = 0; index < calls.size(); index++) {
                Map<String, Object> call = calls.get(index);
                boolean finalAttempt = index == calls.size() - 1;
                if (finalAttempt) {
                    for (String field : List.of("profile", "vendor", "runner", "code", "ok",
                            "cost_usd", "duration_millis", "tokens")) {
                        inherit(call, stage, field);
                    }
                    if (call.get("vendor_attempt_id") == null) inherit(call, stage, "model_reported");
                }
            }
            return calls;
        }
        return List.of(stage);
    }

    private static void inherit(Map<String, Object> target, Map<String, Object> source, String field) {
        if (target.get(field) == null && source.get(field) != null) target.put(field, source.get(field));
    }

    private static List<Map<String, Object>> failovers(List<Map<String, Object>> stages) {
        List<Map<String, Object>> switches = new ArrayList<>();
        for (Map<String, Object> stage : stages) {
            if (!"role".equals(stage.get("kind"))) continue;
            for (Map<String, Object> event : RoleMeasurements.failovers(stage)) {
                Map<String, Object> one = new LinkedHashMap<>(event);
                one.put("step", stage.get("step"));
                one.put("attempt", stage.get("attempt"));
                one.put("from", event.get("from_profile"));
                one.put("to", event.get("to_profile"));
                if (one.get("cause") == null) one.put("cause", failoverCause(one.get("from_code")));
                switches.add(one);
            }
        }
        return List.copyOf(switches);
    }

    private static List<Map<String, Object>> roleFailovers(List<Map<String, Object>> stages) {
        List<Map<String, Object>> all = new ArrayList<>();
        for (Map<String, Object> stage : stages) {
            for (Map<String, Object> event : Maps.mapListOf(stage.get("role_failovers"))) {
                event.putIfAbsent("step", stage.get("step"));
                event.putIfAbsent("attempt", stage.get("attempt"));
                if (event.get("from") == null) event.put("from", event.get("from_profile"));
                if (event.get("to") == null) event.put("to", event.get("to_profile"));
                if (event.get("from_profile") == null) event.put("from_profile", event.get("from"));
                if (event.get("to_profile") == null) event.put("to_profile", event.get("to"));
                all.add(event);
            }
        }
        return List.copyOf(all);
    }

    private static List<Map<String, Object>> blockedFailovers(List<Map<String, Object>> stages) {
        List<Map<String, Object>> all = new ArrayList<>();
        for (Map<String, Object> stage : stages) {
            for (Map<String, Object> event : Maps.mapListOf(stage.get("failover_blocked"))) {
                event.putIfAbsent("step", stage.get("step"));
                event.putIfAbsent("attempt", stage.get("attempt"));
                all.add(event);
            }
        }
        return List.copyOf(all);
    }

    private static String failoverCause(Object code) {
        String value = code == null ? "" : String.valueOf(code);
        return switch (value) {
            case "role_command_failed" -> "vendor_call_failed";
            case "role_vendor_unavailable" -> "vendor_unavailable";
            case "role_timeout" -> "role_timeout";
            case "role_artifact_unparseable", "role_artifact_incomplete",
                    "role_artifact_schema_violation" -> "artifact_invalid";
            case "role_quota_exhausted" -> "role_quota_exhausted";
            default -> value.isEmpty() ? null : value;
        };
    }

    static Map<String, Object> visual(List<Map<String, Object>> stages) {
        Map<String, Object> visual = new LinkedHashMap<>();
        List<Map<String, Object>> scenarios = new ArrayList<>();
        Map<String, Object> screenshotsByPath = new LinkedHashMap<>();
        boolean ran = false;
        Boolean last = null;
        long attempts = 0;
        int lastCount = 0;
        for (Map<String, Object> stage : stages) {
            if (!"visual_harness".equals(stage.get("kind"))) continue;
            ran = true;
            attempts++;
            last = stage.get("ok") instanceof Boolean value ? value : null;
            lastCount = dev.oseer.gate.VisualQaRunner.screenshotCount(stage.get("screenshots"));
            scenarios.addAll(Maps.mapListOf(stage.get("scenarios")));
            for (Map<String, Object> shot : Maps.mapListOf(stage.get("screenshots"))) {
                screenshotsByPath.putIfAbsent(text(shot.get("path")), shot);
            }
        }
        visual.put("ran", ran);
        visual.put("passed", last);
        visual.put("scenarios", scenarios);
        visual.put("screenshots", new ArrayList<>(screenshotsByPath.values()));
        // The count beside `passed` is the attempt `passed` describes, counted the way the
        // narration counts it; `screenshots` keeps every attempt's files (#39).
        visual.put("screenshot_count", (long) lastCount);
        visual.put("attempts", attempts);
        return visual;
    }

    private static Map<String, Object> totals(Map<String, Object> summary, List<Map<String, Object>> stages) {
        long roleRuns = 0;
        long failedRoleRuns = 0;
        long unchargedRoleRuns = 0;
        long gateRuns = 0;
        long failedGateRuns = 0;
        for (Map<String, Object> stage : stages) {
            if ("role".equals(stage.get("kind"))) {
                List<Map<String, Object>> calls = callsOf(stage);
                long uncharged = calls.stream().filter(c -> Boolean.FALSE.equals(c.get("budget_charged"))).count();
                unchargedRoleRuns += uncharged;
                roleRuns += calls.size() - uncharged;
                failedRoleRuns += calls.stream()
                        .filter(c -> Boolean.FALSE.equals(c.get("ok")) && !Boolean.FALSE.equals(c.get("budget_charged")))
                        .count();
            } else {
                gateRuns++;
                if (Boolean.FALSE.equals(stage.get("ok"))) failedGateRuns++;
            }
        }
        Map<String, Object> totals = new LinkedHashMap<>();
        totals.put("role_runs", roleRuns);
        totals.put("failed_role_runs", failedRoleRuns);
        if (unchargedRoleRuns > 0) totals.put("uncharged_role_runs", unchargedRoleRuns);
        totals.put("machine_stage_runs", gateRuns);
        totals.put("failed_machine_stage_runs", failedGateRuns);
        totals.put("fix_rounds", summary.get("attempts_used"));
        totals.put("cost_usd_reported_by_loop", summary.get("total_cost_usd"));
        totals.put("role_runs_reported_by_loop", summary.get("role_runs"));
        totals.put("budget_max_role_runs", summary.get("budget_max_role_runs"));
        totals.put("budget_max_cost_usd", summary.get("budget_max_cost_usd"));
        return totals;
    }

    // --------------------------------------------------------------------------- utility

    private String goalOf(Path projectRoot, Map<String, Object> summary) {
        if (!(summary.get("task_id") instanceof String)) return null;
        Path file = projectRoot.resolve(ContractRef.file(summary));
        if (!Files.isRegularFile(file)) return null;
        try {
            Object parsed = Yaml.parse(Files.readString(file, StandardCharsets.UTF_8));
            return parsed instanceof Map<?, ?> map && map.get("goal") instanceof String goal ? goal : null;
        } catch (RuntimeException | IOException unreadable) {
            LOG.debug("Unable to read task goal from " + file, unreadable);
            return null;
        }
    }

    private List<String> changedFiles(Path projectRoot, Object base) {
        if (!(base instanceof String commit) || commit.isBlank()) return List.of();
        try {
            return List.copyOf(new GitRepository(projectRoot, processes).changedPaths(commit));
        } catch (Exception notARepositoryAnyMore) {
            LOG.debug("Unable to compute changed files against " + commit, notARepositoryAnyMore);
            return List.of();
        }
    }

    private static void accumulate(Map<String, Object> row, String total, String unknown, Object value) {
        if (value instanceof Number number && Double.isFinite(number.doubleValue()) && number.doubleValue() >= 0) {
            row.put(total, ((Number) row.get(total)).doubleValue() + number.doubleValue());
        } else if (unknown != null) {
            row.put(unknown, Maps.longOf(row.get(unknown), 0L) + 1);
        }
    }

    private static boolean accumulateLong(Map<String, Object> row, String total, String unknown, Object value) {
        if (value instanceof Number number && Double.isFinite(number.doubleValue())
                && number.longValue() >= 0 && number.doubleValue() >= 0) {
            row.put(total, Maps.longOf(row.get(total), 0L) + number.longValue());
            return true;
        }
        if (unknown != null) row.put(unknown, Maps.longOf(row.get(unknown), 0L) + 1);
        return false;
    }

    private static Object token(Map<String, Object> tokens, String field) {
        return Maps.firstNonNull(tokens, field, field + "_tokens", field + "Tokens");
    }

    private static Object first(Object preferred, Object fallback) {
        return preferred != null ? preferred : fallback;
    }

    private static String dimension(Object value) {
        return value instanceof String text && !text.isBlank() ? text : "<unknown>";
    }

    private static String text(Object value) {
        return value == null ? "?" : String.valueOf(value);
    }

    private static Map<String, Object> readJson(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            throw new IOException("no task-run.json at " + file + "; this run never reached a summary");
        }
        return Json.parseObject(Files.readString(file, StandardCharsets.UTF_8));
    }

    private static Map<String, Object> readOptionalJson(Path file) {
        try {
            return Files.isRegularFile(file)
                    ? Json.parseObject(Files.readString(file, StandardCharsets.UTF_8)) : null;
        } catch (IOException | RuntimeException unreadable) {
            LOG.debug("Ignoring unreadable optional JSON report " + file, unreadable);
            return null;
        }
    }
}
