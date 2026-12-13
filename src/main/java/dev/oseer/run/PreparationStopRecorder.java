package dev.oseer.run;

import dev.oseer.approval.ApprovalStore;
import dev.oseer.approval.HumanDecision;
import dev.oseer.config.ConfigLoader;
import dev.oseer.config.ProjectConfig;
import dev.oseer.config.TaskSpec;
import dev.oseer.config.UserConfig;
import dev.oseer.core.Maps;
import dev.oseer.core.OseerLog;
import dev.oseer.core.Platform;
import dev.oseer.execution.orca.OrcaDecisionGate;
import dev.oseer.execution.orca.OrcaLifecycle;
import dev.oseer.ledger.EvidenceLedger;
import dev.oseer.process.ProcessRunner;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Records preparation stops (summary, pending decision, Orca gate, workspace card, corpus
 * visibility) and measures reservation estimates for {@link DoCommand}.
 */
final class PreparationStopRecorder {

    private static final OseerLog LOG = OseerLog.of(PreparationStopRecorder.class);

    private PreparationStopRecorder() {}

    static TaskSpec.ResolvedTask measureForReservation(Path root, ProjectConfig project,
                                                       String taskId, DoCommand.Options options,
                                                       String scope, String risk, boolean contractExists) {
        if (contractExists) {
            try {
                return new ConfigLoader().load(root, taskId).resolved();
            } catch (Exception unreadable) {
                LOG.debug("Falling back to synthetic reservation estimate for unreadable contract " + taskId,
                        unreadable);
            }
        }
        boolean quick = "quick".equals(options.mode());
        long maxRoleRuns = options.maxRoleRuns() != null ? options.maxRoleRuns() : quick ? 3 : 6;
        double maxCostUsd = options.maxCostUsd() != null ? options.maxCostUsd() : 20.0;
        TaskSpec.Budget budget = new TaskSpec.Budget(maxRoleRuns, maxCostUsd, null, null,
                options.maxCostUsd() == null ? "off" : "threshold");
        return new TaskSpec.ResolvedTask(
                taskId,
                options.goal(),
                List.of(),
                risk,
                project.baseRef(),
                List.copyOf(project.scopes().getOrDefault(scope, List.of())),
                List.of(),
                List.of(),
                new TaskSpec.Authority(true, false, false),
                new TaskSpec.VisualQa(false, List.of(), null, null),
                budget,
                quick ? 1 : project.defaultMaxFixAttempts(),
                project.defaultTimeoutMinutes());
    }

    static void attachCorpusVisibility(Map<String, Object> report, Path root, String runId, Path home) {
        if (report == null || root == null || runId == null) return;
        try {
            new EvidenceLedger(root, runId, home).recordCorpusVisibility(report);
        } catch (Exception failure) {
            LOG.debug("Failed to record corpus visibility for " + runId, failure);
            report.putIfAbsent("corpus_status", "error");
            report.put("tree_safe_to_delete", false);
        }
    }

    static Map<String, Object> chainAfter(RunChain earlier, String runId, Preparation.Outcome prepared) {
        Map<String, Object> chain = new LinkedHashMap<>();
        List<String> runs = new ArrayList<>(earlier.runs());
        runs.add(runId);
        chain.put("runs", runs);
        chain.put("role_runs", earlier.roleRuns() + prepared.roleRuns());
        chain.put("cost_usd", earlier.costUsd() + prepared.costUsd());
        chain.put("unpriced_calls", earlier.unpricedCalls() + prepared.unpriced());
        chain.put("tokens", earlier.tokens() + prepared.tokens());
        chain.put("unmetered_calls", earlier.unmeteredCalls() + prepared.unmetered());
        if (earlier.unpricedChargeUsd() > 0) chain.put("cost_cap_unpriced_charge_usd", earlier.unpricedChargeUsd());
        chain.put("fix_attempts", earlier.fixAttempts());
        chain.put("elapsed_seconds", earlier.elapsedSeconds());
        chain.put("elapsed_known", earlier.elapsedKnown());
        chain.put("blocking_reviews_seen", earlier.blockingReviewsSeen());
        chain.put("escalation_rung", earlier.escalationRung());
        return chain;
    }

    static void recordPreparationStop(
            ProcessRunner processes, Workspace.Source board, boolean orcaGate,
            Path root, UserConfig user, String taskId, String runId,
            Preparation.Outcome prepared, Map<String, Object> report) throws Exception {
        EvidenceLedger ledger = new EvidenceLedger(root, runId, user.home());
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("run_id", runId);
        summary.put("task_id", taskId);
        summary.put("ok", false);
        summary.put("reason", prepared.code());
        if (report.get("continued_from") instanceof String from) summary.put("continued_from", from);
        summary.put("next_action", "human_escalation");
        summary.put("prepare", report.get("prepare"));
        summary.put("goal", report.get("goal"));
        if (report.get("scope") != null) summary.put("scope", report.get("scope"));
        if (report.get("risk") != null) summary.put("risk", report.get("risk"));
        if (report.get(PlanIntent.KEY) instanceof Map<?, ?> intent) {
            summary.put(PlanIntent.KEY, intent);
            // Where every continuation already looks for the models this run was given.
            if (intent.get("run_override") instanceof Map<?, ?> chosen) summary.put("run_override", chosen);
        }
        summary.put("dry_run", false);
        summary.put("role_runs", (long) prepared.roleRuns());
        summary.put("total_cost_usd", prepared.costUsd());
        summary.put("unpriced_calls", (long) prepared.unpriced());
        summary.put("preparation_role_runs", (long) prepared.roleRuns());
        summary.put("preparation_cost_usd", prepared.costUsd());
        summary.put("preparation_unpriced", (long) prepared.unpriced());
        // The chain this stop belongs to, so the next replan or proceed starts from what every
        // earlier stop already spent, not from this preparation's calls alone.
        RunChain earlier = summary.get("continued_from") instanceof String from
                ? RunChain.after(root, from) : RunChain.NONE;
        summary.put("chain", chainAfter(earlier, runId, prepared));
        summary.put("steps", prepared.calls());
        if (prepared.planReview() != null) {
            summary.put("plan_review", prepared.planReview());
            summary.put("finding_history", planFindings(prepared.planReview()));
        }
        if (prepared.written() != null) summary.put("task_file", prepared.written().file().toString());
        summary.put("message", prepared.message() == null ? prepared.code() : prepared.message());
        summary.put("candidate_review_passed", false);
        summary.put("next_step", NextStep.of(prepared.code(), summary, root));
        summary.put("safe_next_step", "oseer report " + runId + " --text");

        Path file = ledger.writeReport("task-run", summary);
        ApprovalStore store = new ApprovalStore(root);
        HumanDecision decision = store.createPreparationStop(runId, taskId, prepared.code(), file, null);
        summary.put("decision_path", Platform.relativePortablePath(root, store.decisionPath(runId)));
        summary.put("decision_state", decision.state().jsonValue());
        summary.put("decision_kind", decision.kind().jsonValue());
        summary.put("decision_reason", decision.reason());
        summary.put("decision_options", decision.options());
        summary.put("decision_updated_at", decision.updatedAt().toString());
        summary.put("approve_with", "oseer approve " + runId
                + " --decision " + decision.options().get(0)
                + " --expected-updated-at " + decision.updatedAt());
        if (!orcaGate) {
            summary.put("orca_gate", Map.of("published", false, "reason", "disabled"));
        } else {
            OrcaDecisionGate.Publication published = new OrcaDecisionGate(processes)
                    .publish(root, new OrcaLifecycle(root, runId), decision, taskId);
            summary.put("orca_gate", published.toMap());
        }
        ledger.writeReport("task-run", summary);
        ledger.append("human_decision_pending", Map.of(
                "run_id", runId, "kind", decision.kind().jsonValue(),
                "path", summary.get("decision_path")));
        ledger.append("task_run", summary);
        ledger.recordCorpusVisibility(summary);
        ledger.writeReport("task-run", summary);

        for (String key : List.of("decision_path", "decision_state", "decision_kind",
                "decision_reason", "decision_options", "decision_updated_at", "approve_with",
                "orca_gate", "next_step", "safe_next_step")) {
            report.put(key, summary.get(key));
        }
        Workspace card = Workspace.guarded(board.at(root));
        card.state(Workspace.State.WAITING_FOR_HUMAN);
        card.note("stopped: " + prepared.code() + " · " + prepared.roleRuns() + " call(s) · "
                + Progress.money(prepared.costUsd())
                + " · oseer approve " + runId + " --decision "
                + String.join("|", decision.options()));
    }

    private static List<Map<String, Object>> planFindings(Map<String, Object> planReview) {
        if (!(planReview.get("history") instanceof List<?> history)) return List.of();
        List<Map<String, Object>> rounds = new ArrayList<>();
        for (Object item : history) {
            if (!(item instanceof Map<?, ?> round)) continue;
            Map<String, Object> copy = Maps.copyMap(round);
            copy.put("stage", "plan-review");
            if (!copy.containsKey("attempt")) copy.put("attempt", copy.get("round"));
            rounds.add(copy);
        }
        return rounds;
    }
}
