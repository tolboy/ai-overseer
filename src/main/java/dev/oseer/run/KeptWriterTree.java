package dev.oseer.run;

import dev.oseer.approval.ApprovalStore;
import dev.oseer.approval.HumanDecision;
import dev.oseer.config.TaskSpec;
import dev.oseer.config.UserConfig;
import dev.oseer.config.Workflow;
import dev.oseer.core.Maps;
import dev.oseer.json.Json;
import dev.oseer.run.TaskLoop.Continuation;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Why a continuation may not keep the prior writer's tree, or null when every binding holds.
 *
 * Compared under the worktree lease before routing or gates, and again when the writer
 * stage is about to be skipped. The acceptance digest is the selected task file only:
 * two YAML files can share a task id and leave the directory digest unchanged.
 */
final class KeptWriterTree {
    private KeptWriterTree() {}

    static String refusal(Path root, Continuation carried, Map<String, Object> summary,
                          String fingerprint, Workflow workflow, UserConfig user,
                          TaskSpec.ResolvedTask task) {
        if (carried == null || carried.fromRunId() == null || carried.fromRunId().isBlank()) {
            return "the advance-to-gates decision cannot be read";
        }
        HumanDecision decision;
        try {
            decision = new ApprovalStore(root).read(carried.fromRunId());
        } catch (Exception unreadable) {
            return "the advance-to-gates decision cannot be read";
        }
        if (decision.state() != HumanDecision.State.RESOLVED) {
            return "the advance-to-gates decision is not resolved";
        }
        if (!HumanDecision.ADVANCE_TO_GATES.equals(decision.decision())) {
            return "the recorded decision is not advance-to-gates";
        }
        if (!HumanDecision.WRITER_BLOCKED_BY_HOST_DESKTOP.equals(decision.reason())) {
            return "advance-to-gates is not bound to a host-desktop stop";
        }
        if (task == null || !task.id().equals(decision.taskId())) {
            return "the decision belongs to another task";
        }
        Map<String, Object> prior;
        try {
            Path file = root.resolve(".oseer/runs").resolve(carried.fromRunId()).resolve("task-run.json");
            prior = Json.parseObject(Files.readString(file));
        } catch (Exception unreadable) {
            return "the prior run cannot prove the same acceptance, diff base and contract";
        }
        if (!sameText(summary.get("acceptance_sha256"), prior.get("acceptance_sha256"))) {
            return "the selected acceptance changed since the advance-to-gates decision";
        }
        if (!sameText(summary.get("diff_base_commit"), prior.get("diff_base_commit"))) {
            return "the diff base changed since the advance-to-gates decision";
        }
        if (!sameText(summary.get("contract_sha256"), prior.get("contract_sha256"))) {
            return "the contract changed since the advance-to-gates decision";
        }
        String expected = decision.candidateFingerprint();
        if (fingerprint == null || fingerprint.isBlank() || expected == null || !fingerprint.equals(expected)) {
            return "the worktree changed since the advance-to-gates decision";
        }
        return writerWorkProblem(prior, workflow, user, task);
    }

    /**
     * The prior run's writer receipts, judged against the workflow this continuation will
     * actually run. A missing receipt, an earlier subtask that failed, or a later writer
     * that is still active means the authorization would skip work.
     */
    static String writerWorkProblem(Map<String, Object> prior, Workflow workflow, UserConfig user,
                                    TaskSpec.ResolvedTask task) {
        if (!(prior.get("environment_block") instanceof Map<?, ?> block)) {
            return "the prior run does not prove the writer finished";
        }
        String stageName = block.get("stage") instanceof String name && !name.isBlank() ? name : null;
        if (stageName == null || workflow == null || task == null) {
            return "the prior run does not prove the writer finished";
        }
        Workflow.Stage named = null;
        for (Workflow.Stage stage : workflow.stages()) {
            if (stage.name().equals(stageName)) {
                named = stage;
                break;
            }
        }
        if (named == null) return "writer work remains on the run this decision keeps";
        Workflow.Stage writer = writerOf(workflow, named);
        if (writer == null) return "writer work remains on the run this decision keeps";
        int planned = task.subtasks().size();
        if (prior.get("subtasks_total") instanceof Number total && total.intValue() > planned) {
            planned = total.intValue();
        }
        // The continuation skips every active implementer up to the stopped one, not only
        // the stage named on the decision. A policy edit that inserts an earlier writer
        // would otherwise keep a tree that writer never touched.
        List<Map<String, Object>> steps = Maps.mapListOf(prior.get("steps"));
        boolean reviewByRisk = user != null && user.policy() != null
                && user.policy().reviewRequired(task.risk());
        boolean reached = false;
        for (Workflow.Stage stage : workflow.stages()) {
            if (stage.kind() != Workflow.Kind.ROLE || !"implementer".equals(stage.role())) continue;
            if (WorkflowAdmission.skipReason(stage, user, task, reviewByRisk) != null) continue;
            boolean stopped = stage == writer || stage.name().equals(writer.name());
            if (!dispatched(steps, stage.name(), planned, !stopped)) {
                return "writer work remains on the run this decision keeps";
            }
            if (stage == writer || stage.name().equals(writer.name())) {
                reached = true;
                break;
            }
        }
        if (!reached) return "writer work remains on the run this decision keeps";
        if (laterActiveWriter(workflow, writer, user, task)) {
            return "writer work remains on the run this decision keeps";
        }
        return null;
    }

    /**
     * Every planned subtask of {@code stage} was dispatched, and no earlier one failed.
     * A repair row (no subtask index) is not a dispatch of the missing subtask.
     * With no subtasks, one non-repair receipt for the stage is enough.
     * The stopped writer may end on a blocked receipt. Earlier writers must be ok.
     */
    static boolean dispatched(List<Map<String, Object>> steps, String stage, int planned) {
        return dispatched(steps, stage, planned, false);
    }

    /**
     * {@code requireAllOk} is for an earlier implementer: every counted receipt must be
     * {@code ok:true}. The stopped writer passes false so its own blocked receipt still
     * counts. A reviewer row that reused the stage name does not count, and neither does
     * a reused, kept, dry-run, or repair row.
     */
    static boolean dispatched(List<Map<String, Object>> steps, String stage, int planned,
                              boolean requireAllOk) {
        List<Map<String, Object>> receipts = new ArrayList<>();
        if (steps != null) {
            for (Map<String, Object> step : steps) {
                if (!stage.equals(step.get("stage")) || repair(step) || !implementerReceipt(step)
                        || notADispatch(step)) {
                    continue;
                }
                receipts.add(step);
            }
        }
        if (planned <= 0) {
            if (receipts.isEmpty()) return false;
            if (!requireAllOk) return true;
            for (Map<String, Object> row : receipts) {
                if (Boolean.TRUE.equals(row.get("ok"))) return true;
            }
            return false;
        }
        boolean[] seen = new boolean[planned];
        for (Map<String, Object> row : receipts) {
            if (!(row.get("subtask_index") instanceof Number index)) return false;
            long number = index.longValue();
            long total = row.get("subtasks_total") instanceof Number declared ? declared.longValue() : -1L;
            if (total != planned || number < 1 || number > planned) return false;
            boolean ok = Boolean.TRUE.equals(row.get("ok"));
            if (requireAllOk && !ok) return false;
            // The failure that stops the writer has to be the last planned subtask.
            if (number < planned && !ok) return false;
            seen[(int) number - 1] = true;
        }
        for (boolean present : seen) {
            if (!present) return false;
        }
        return true;
    }

    /** A later implementer this workflow will actually run. A skipped one does not count. */
    static boolean laterActiveWriter(Workflow workflow, Workflow.Stage writer, UserConfig user,
                                     TaskSpec.ResolvedTask task) {
        if (workflow == null || writer == null || task == null) return true;
        List<Workflow.Stage> stages = workflow.stages();
        int at = stages.indexOf(writer);
        if (at < 0) return true;
        boolean reviewByRisk = user != null && user.policy() != null
                && user.policy().reviewRequired(task.risk());
        for (int index = at + 1; index < stages.size(); index++) {
            Workflow.Stage later = stages.get(index);
            if (later.kind() == Workflow.Kind.ROLE && "implementer".equals(later.role())
                    && WorkflowAdmission.skipReason(later, user, task, reviewByRisk) == null) {
                return true;
            }
        }
        return false;
    }

    private static Workflow.Stage writerOf(Workflow workflow, Workflow.Stage named) {
        if (named.kind() == Workflow.Kind.ROLE && "implementer".equals(named.role())) return named;
        String role = named.fixWith();
        if (role == null) return null;
        for (Workflow.Stage stage : workflow.stages()) {
            if (stage.kind() == Workflow.Kind.ROLE && role.equals(stage.role())) return stage;
        }
        return null;
    }

    private static boolean implementerReceipt(Map<String, Object> step) {
        Object role = step.get("step");
        if (role == null) role = step.get("role");
        return "implementer".equals(String.valueOf(role));
    }

    /** Reused, kept, and dry-run rows are not a dispatch of this run's writer. */
    private static boolean notADispatch(Map<String, Object> step) {
        if (Boolean.TRUE.equals(step.get("dry_run"))) return true;
        if (Boolean.TRUE.equals(step.get("reused")) || step.get("reused_from") != null) return true;
        if (Boolean.TRUE.equals(step.get("kept")) || step.get("kept_from_run") != null) return true;
        return "writer_tree_kept".equals(step.get("code"));
    }

    private static boolean repair(Map<String, Object> step) {
        if (step.get("fix_for") != null) return true;
        return step.get("fix_round") != null && !(step.get("subtask_index") instanceof Number);
    }

    private static boolean sameText(Object current, Object prior) {
        return current instanceof String left && !left.isBlank()
                && prior instanceof String right && left.equals(right);
    }
}
