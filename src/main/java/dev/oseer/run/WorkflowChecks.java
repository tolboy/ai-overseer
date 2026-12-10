package dev.oseer.run;

import dev.oseer.config.Workflow;
import dev.oseer.gate.GateRunner;
import dev.oseer.gate.VisualQaRunner;
import dev.oseer.role.RoleResolver;
import dev.oseer.role.RoleRunner;

import java.util.LinkedHashMap;
import java.util.Map;

/** Dispatches acceptance checks and supplies each visual reviewer with its declared harness output. */
final class WorkflowChecks {
    private final WorkflowPlan plan;
    private final CandidateBaseline baseline;
    private final WorkflowEvidence evidence;
    private final GateRunner gates;
    private final VisualStage visuals;
    private final Map<String, VisualQaRunner.Outcome> harness = new LinkedHashMap<>();

    WorkflowChecks(WorkflowPlan plan, CandidateBaseline baseline, WorkflowEvidence evidence,
                   GateRunner gates, VisualStage visuals) {
        this.plan = plan;
        this.baseline = baseline;
        this.evidence = evidence;
        this.gates = gates;
        this.visuals = visuals;
    }

    StageOutcome machineGates(Workflow.Stage stage, int attempt) throws Exception {
        String id = StageIds.stageRunId(evidence.runId(), plan.workflow(), stage, attempt);
        StageOutcome outcome = GateStage.runGates(gates, plan.loaded(), id, attempt, plan.dryRun(),
                evidence.steps(), baseline.contractSnapshot(), baseline.diffBaseCommit());
        // A later repair can change the tree after this receipt. The fingerprint says which
        // tree passed, so a kept-writer success cannot reuse a receipt from an earlier one.
        if (outcome instanceof StageOutcome.Gate gate && !evidence.steps().isEmpty()) {
            Map<String, Object> step = evidence.steps().getLast();
            Map<String, Object> data = gate.outcome().data() == null ? Map.of() : gate.outcome().data();
            Object before = data.get("source_fingerprint_before");
            Object after = data.get("source_fingerprint_after");
            if (before instanceof String verified && after instanceof String live) {
                // The receipt is the tree the commands started on and finished on. A rewrite in
                // between is not a passing gate, even if the runner reported ok. A missing pair
                // is not filled in from the live tree: a kept-tree receipt has to carry its own.
                if (verified.equals(live) && gate.outcome().ok()) {
                    step.put("candidate_fingerprint", verified);
                } else if (!verified.equals(live)) {
                    step.put("ok", false);
                    step.put("code", "acceptance_mutated_source");
                    if (gate.outcome().ok()) {
                        Map<String, Object> failed = new LinkedHashMap<>(data);
                        failed.put("ok", false);
                        failed.put("code", "acceptance_mutated_source");
                        return new StageOutcome.Gate(new GateRunner.Outcome(false,
                                "acceptance_mutated_source", gate.outcome().report(), failed));
                    }
                }
            }
        }
        return outcome;
    }

    StageOutcome browserHarness(Workflow.Stage stage, int attempt) throws Exception {
        String id = StageIds.stageRunId(evidence.runId(), plan.workflow(), stage, attempt);
        StageOutcome outcome = visuals.runVisual(plan.loaded(), id, attempt, plan.dryRun(),
                evidence.steps(), plan.user().home());
        if (outcome instanceof StageOutcome.Visual completed) {
            harness.put(stage.name(), completed.outcome());
        }
        return outcome;
    }

    RoleRunner.Outcome visualReview(Workflow.Stage stage, int attempt, RoleRunner roles,
                                    RoleResolver.Writers avoid, RunBudget budget) throws Exception {
        VisualQaRunner.Outcome source = stage.acquiresEvidence() ? null : harness.get(stage.sees());
        return visuals.runVisualRole(plan.loaded(), plan.user(), roles, evidence.runId(),
                plan.workflow(), stage, attempt, avoid, source, plan.dryRun(), evidence.steps(), budget);
    }
}
