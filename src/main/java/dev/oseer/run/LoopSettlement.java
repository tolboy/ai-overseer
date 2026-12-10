package dev.oseer.run;

import dev.oseer.approval.ApprovalStore;
import dev.oseer.approval.HumanDecision;
import dev.oseer.config.TaskSpec;
import dev.oseer.config.UserConfig;
import dev.oseer.core.Platform;
import dev.oseer.git.GitRepository;
import dev.oseer.ledger.EvidenceLedger;
import dev.oseer.process.ProcessRunner;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Settles terminal outcomes of {@link TaskLoop}: dry-run previews, ready-for-human gates,
 * contract-gap amendment stops, failure escalations, and signal interruptions.
 */
final class LoopSettlement {

    private final ProcessRunner processes;
    private final Progress progress;
    private final Workspace workspace;
    private final boolean orcaGate;

    LoopSettlement(ProcessRunner processes, Progress progress, Workspace workspace, boolean orcaGate) {
        this.processes = processes;
        this.progress = progress;
        this.workspace = workspace;
        this.orcaGate = orcaGate;
    }

    TaskLoop.Outcome finishDryRun(EvidenceLedger ledger, Map<String, Object> summary,
                                  TaskSpec.ResolvedTask task, CallPlan callPlan) throws Exception {
        summary.put("reason", "dry_run");
        summary.put("next_action", "none");
        Path file = ledger.writeReport("task-run", summary);
        ledger.append("task_dry_run", summary);
        ledger.recordCorpusVisibility(summary);
        ledger.writeReport("task-run", summary);
        progress.blank();
        progress.line("done  dry_run   nothing was dispatched and nothing was spent");
        long cap = task.budget().maxRoleRuns();
        progress.line("      requested cap " + (cap > 0 ? cap + " vendor call(s)" : "none")
                + "; a clean pass needs " + callPlan.minimumToFinish()
                + " (" + String.join(", ", callPlan.payingStages()) + ")");
        if (cap > 0 && cap < callPlan.minimumToFinish()) {
            progress.line("      that cap cannot finish this chain"
                    + (task.reviewOnly() ? "" : " even with no repairs"));
        }
        progress.line("      max_cost_usd " + Progress.money(task.budget().maxCostUsd())
                + (task.budget().maxCostUsd() == 0 ? " disables the money limit"
                : task.budget().strictCostCap() ? " is a strict cap reserved against declared call bounds"
                : " is a threshold on the spend vendors report, not a strict cap"));
        if (task.reviewOnly()) {
            progress.line("      review mode: findings stop the run for a person; no repair round is paid for");
        }
        for (Map<String, Object> branch : task.reviewOnly()
                ? List.<Map<String, Object>>of() : StepQueries.recoveryBranches(summary)) {
            progress.line("      if " + branch.get("stage") + " sends the work back: "
                    + branch.get("calls_to_repair_and_finish") + " call(s) to repair and "
                    + "finish — " + (Boolean.TRUE.equals(branch.get("reachable_under_cap"))
                        ? "affordable" : "NOT affordable under this cap"));
        }
        if (summary.get("would_stop") != null) {
            progress.line("      a real run would stop here: " + summary.get("would_stop"));
            progress.line("      " + summary.get("resolution"));
        }
        progress.blank();
        return new TaskLoop.Outcome(true, "dry_run", "none", file, summary);
    }

    /**
     * The fingerprint the success decision is bound to.
     *
     * An ordinary run has no kept-writer continuation, so the person accepts the live tree
     * even when a repair followed a gate that will not recheck. A kept-tree continuation is
     * bound only to the last verified gate fingerprint. A reused or dry-run gate row is not
     * that receipt. When that fingerprint is missing or does not match the live tree, return
     * null and do not settle: the passing gate was not on the tree a person would accept.
     */
    static String fingerprintForSuccess(List<Map<String, Object>> steps, String live, boolean writerKept) {
        if (!writerKept) return live;
        String verified = verifiedGateFingerprint(steps);
        if (verified == null || live == null || !verified.equals(live)) return null;
        return verified;
    }

    /** Latest passing gates receipt that was actually run, ignoring reused and dry-run rows. */
    private static String verifiedGateFingerprint(List<Map<String, Object>> steps) {
        if (steps == null) return null;
        for (int index = steps.size() - 1; index >= 0; index--) {
            Map<String, Object> step = steps.get(index);
            if (!"gates".equals(String.valueOf(step.get("step")))) continue;
            if (!Boolean.TRUE.equals(step.get("ok"))) continue;
            if (Boolean.TRUE.equals(step.get("dry_run")) || Boolean.TRUE.equals(step.get("reused"))
                    || step.get("reused_from") != null) {
                continue;
            }
            if (step.get("candidate_fingerprint") instanceof String verified && !verified.isBlank()) {
                return verified;
            }
            return null;
        }
        return null;
    }

    TaskLoop.Outcome finishReadyForHuman(
            Path root,
            String runId,
            String diffBaseCommit,
            UserConfig user,
            TaskSpec.ResolvedTask task,
            CallPlan callPlan,
            GitRepository git,
            EvidenceLedger ledger,
            Map<String, Object> summary,
            List<Map<String, Object>> steps,
            List<String> stale,
            int attempt,
            RunBudget budget,
            boolean writerKept) throws Exception {
        List<Map<String, Object>> gaps = task.reviewOnly()
                ? List.of() : TaskLoop.contractGapsToPlan(user, summary);
        if (!gaps.isEmpty()) {
            TaskLoop.Outcome amended = maybeRouteContractGaps(gaps, user, callPlan, budget,
                    ledger, summary, steps, attempt);
            if (amended != null) return amended;
        }

        String liveFingerprint = git.sourceFingerprint(diffBaseCommit);
        String bound = fingerprintForSuccess(steps, liveFingerprint, writerKept);
        if (bound == null) {
            if (summary.get("kept_writer_tree") == null) {
                Map<String, Object> refused = new LinkedHashMap<>();
                if (summary.get("continued_from") != null) {
                    refused.put("from_run", String.valueOf(summary.get("continued_from")));
                }
                refused.put("refused", "the passing gate receipt does not match the live tree");
                summary.put("kept_writer_tree", refused);
            }
            return stop(ledger, summary, "kept_writer_tree_ungated", steps, attempt, budget);
        }

        summary.put("reason", "ready_for_human");
        summary.put("safe_next_step", "oseer approve " + runId + " --decision accept|reject");
        summary.put("next_step", NextStep.of("ready_for_human", summary, root));
        summary.put("next_action", "human_gate");
        Path file = ledger.writeReport("task-run", summary);
        String verdict = buildHumanGateVerdict(summary, steps, stale);
        HumanDecision decision = new ApprovalStore(root).createSuccess(runId, task.id(),
                verdict, file, bound,
                task.budget().gateTtlHours() == null ? null
                        : Duration.ofHours(task.budget().gateTtlHours()));
        if (decision.expiresAt() != null) {
            summary.put("gate_expires_at", decision.expiresAt().toString());
        }
        DecisionRecord.addDecision(summary, root, decision);
        DecisionRecord.publishGate(orcaGate, processes, summary, root, decision, task.goal());
        ledger.writeReport("task-run", summary);
        ledger.append("human_decision_pending", Map.of(
                "run_id", runId, "kind", decision.kind().jsonValue(),
                "path", Platform.relativePortablePath(root, new ApprovalStore(root).decisionPath(runId))));
        ledger.append("task_run", summary);
        ledger.recordCorpusVisibility(summary);
        ledger.writeReport("task-run", summary);
        RunNarration.footer(progress, workspace, root, runId, "ready_for_human", "human_gate", budget, summary);
        return new TaskLoop.Outcome(true, "ready_for_human", "human_gate", file, summary);
    }

    TaskLoop.Outcome stop(EvidenceLedger ledger, Map<String, Object> summary, String reason,
                          List<Map<String, Object>> steps, int attempt, RunBudget budget)
            throws Exception {
        summary.put("ok", false);
        summary.put("reason", reason);
        summary.put("next_action", "human_escalation");
        summary.put("attempts_used", (long) attempt);
        summary.put("total_cost_usd", budget.spent());
        summary.put("role_runs", (long) budget.runs());
        summary.put("unpriced_calls", (long) budget.unpriced());
        if (budget.unpricedCharge() > 0) {
            summary.put("cost_cap_unpriced_charge_usd", budget.unpricedCharge());
        }
        summary.put("cost_ceiling_binding", budget.chainUnpriced() == 0);
        RunBudgetSummary.tokens(summary, budget);
        RunChain.describe(summary, budget, String.valueOf(summary.get("run_id")), null, attempt);
        summary.put("steps", steps);
        RunCompletion.describeCompletion(summary);
        RunFailurePolicy.describeInfrastructureStop(reason, summary, steps);
        summary.put("safe_next_step", SafeNextStep.of(reason, summary));
        summary.put("next_step", NextStep.of(reason, summary, ledger.projectRoot()));
        Map<String, Object> proposal = ContractProposal.prepare(ledger.projectRoot(), summary);
        if (!proposal.isEmpty()) summary.put("contract_proposal", proposal);
        Path file = ledger.writeReport("task-run", summary);
        Path root = ledger.projectRoot();
        Object base = summary.get("diff_base_commit");
        String fingerprint = base instanceof String commit
                ? new GitRepository(root, processes).sourceFingerprint(commit) : null;
        Map<String, Object> pending = StepQueries.pendingFailover(steps);
        ApprovalStore store = new ApprovalStore(root);
        String runIdentity = String.valueOf(summary.get("run_id"));
        String taskIdentity = String.valueOf(summary.get("task_id"));
        HumanDecision decision;
        if (pending != null) {
            summary.put("failover_pending", pending);
            decision = store.createFailover(runIdentity, taskIdentity,
                    StepQueries.failoverQuestion(pending), file, fingerprint);
        } else if (!proposal.isEmpty()) {
            decision = store.createPending(runIdentity, taskIdentity, HumanDecision.Kind.CONTRACT_CHANGE,
                    ContractProposal.question(proposal), file, fingerprint);
        } else {
            decision = store.createFailure(runIdentity, taskIdentity, reason, file, fingerprint);
        }
        DecisionRecord.addDecision(summary, root, decision);
        DecisionRecord.publishGate(orcaGate, processes, summary, root, decision, taskIdentity);
        ledger.writeReport("task-run", summary);
        ledger.append("human_decision_pending", Map.of(
                "run_id", decision.runId(), "kind", decision.kind().jsonValue(),
                "path", Platform.relativePortablePath(root, store.decisionPath(decision.runId()))));
        ledger.append("task_run", summary);
        ledger.recordCorpusVisibility(summary);
        ledger.writeReport("task-run", summary);
        RunNarration.footer(progress, workspace, root, runIdentity, reason, "human_escalation", budget, summary);
        return new TaskLoop.Outcome(false, reason, "human_escalation", file, summary);
    }

    void recordInterruption(EvidenceLedger ledger, Map<String, Object> summary,
                            List<Map<String, Object>> steps, int attempt, RunBudget budget) {
        List<Map<String, Object>> finished = null;
        for (int tries = 0; finished == null && tries < 5; tries++) {
            try {
                finished = new ArrayList<>(steps);
            } catch (ConcurrentModificationException moving) {
                Thread.onSpinWait();
            }
        }
        if (finished == null) finished = List.of();
        summary.put("interrupted", Map.of(
                "at", Instant.now().toString(),
                "detail", "the controller was stopped by a signal while a stage was running; "
                        + "stages that had finished keep their receipts"));
        try {
            stop(ledger, summary, TaskLoop.CONTROLLER_INTERRUPTED, finished, attempt, budget);
        } catch (Exception failed) {
            throw new IllegalStateException(failed.getMessage(), failed);
        }
    }

    private TaskLoop.Outcome maybeRouteContractGaps(
            List<Map<String, Object>> gaps, UserConfig user, CallPlan callPlan, RunBudget budget,
            EvidenceLedger ledger, Map<String, Object> summary, List<Map<String, Object>> steps,
            int attempt) throws Exception {
        List<Object> ids = new ArrayList<>();
        for (Map<String, Object> gap : gaps) ids.add(gap.get("id"));
        int calls = Preparation.mostAmendmentCalls(user) + callPlan.readingsWithout("implementer");
        String unaffordable = budget.strict() ? "strict_cost_cap"
                : !budget.hasRoom() ? "budget"
                : budget.remaining() < calls ? "max_role_runs" : null;
        if (unaffordable == null) {
            summary.put("contract_gaps_to_plan", ids);
            summary.put("contract_amendment_calls", (long) calls);
            progress.line("      " + gaps.size() + " reader finding(s) say the acceptance is too weak "
                    + "to have proved this candidate; the planner amends it before the gate");
            return stop(ledger, summary, TaskLoop.CONTRACT_AMENDMENT, steps, attempt, budget);
        }
        Map<String, Object> skipped = new LinkedHashMap<>();
        skipped.put("reason", unaffordable);
        skipped.put("gaps", ids);
        skipped.put("calls_needed", (long) calls);
        if (budget.remaining() != Integer.MAX_VALUE) {
            skipped.put("calls_remaining", (long) budget.remaining());
        }
        summary.put("contract_amendment_skipped", skipped);
        progress.line("      " + gaps.size() + " reader finding(s) say the acceptance is too weak, but "
                + ("strict_cost_cap".equals(unaffordable)
                    ? "a strict cost cap cannot bound what the planner would spend"
                    : "the chain cannot pay for the planner (" + calls + " call(s) at most, with "
                        + "the readings taken again)")
                + "; they go to the gate as listed findings");
        return null;
    }

    /** Which limits moved between the two runs, in words: "call ceiling 4 -> 6, ...". */
    static String budgetMoves(Map<?, ?> budgetOnly) {
        java.util.List<String> moved = new java.util.ArrayList<>();
        String[][] limits = {
                {"max_role_runs", "call ceiling"}, {"max_cost_usd", "cost ceiling"},
                {"max_tokens", "token ceiling"}, {"max_elapsed_minutes", "time ceiling"}};
        for (String[] limit : limits) {
            Object before = budgetOnly.get("prior_" + limit[0]);
            Object now = budgetOnly.get("now_" + limit[0]);
            if (java.util.Objects.equals(String.valueOf(before), String.valueOf(now))) continue;
            moved.add(limit[1] + " " + (before == null ? "none" : before) + " -> " + (now == null ? "none" : now));
        }
        return String.join(", ", moved);
    }

    private static String buildHumanGateVerdict(Map<String, Object> summary,
                                                List<Map<String, Object>> steps,
                                                List<String> stale) {
        StringBuilder verdict = new StringBuilder("every stage that ran passed: ")
                .append(String.join(", ", StepQueries.executedStages(steps)));
        if (summary.get("baseline_reused_from") != null) {
            verdict.append("; project baseline reused from ").append(summary.get("baseline_reused_from"));
        }
        if (summary.get("reused_judgements") instanceof Map<?, ?> reused) {
            verdict.append(". ").append(reused.get("stages"))
                    .append(" were not re-run: they passed this exact tree on run ")
                    .append(reused.get("from"))
                    .append(" and neither the source nor the contract has changed since");
            if (summary.get("contract_change_budget_only") instanceof Map<?, ?> budgetOnly) {
                verdict.append(" — except its budget");
                String moved = budgetMoves(budgetOnly);
                if (!moved.isEmpty()) verdict.append(" (").append(moved).append(")");
                verdict.append(", which is not part of what the work is judged by");
            }
        }
        if (!stale.isEmpty()) {
            verdict.append(". WARNING: ").append(String.join(", ", stale))
                    .append(" last judged an earlier tree; code changed after that and was not judged again");
        }
        if (summary.get("review_assurance") instanceof String assurance) {
            verdict.append(". Review assurance: ").append(assurance)
                    .append("independent".equals(assurance) ? ""
                        : "same_vendor_peer".equals(assurance)
                            ? " (a declared same-vendor pair read it; that is not an independent review)"
                            : "unproven".equals(assurance)
                                ? TaskLoop.unprovenReason(summary)
                                : " (a co-author of the candidate read it)");
        }
        if (summary.get("pending_stages") instanceof List<?> owed && !owed.isEmpty()) {
            List<String> names = new ArrayList<>();
            for (Object row : owed) {
                if (row instanceof Map<?, ?> stage) names.add(String.valueOf(stage.get("stage")));
            }
            verdict.append(". The declared workflow did not finish: ")
                    .append(String.join(", ", names)).append(" never completed");
        }
        return verdict.toString();
    }
}
