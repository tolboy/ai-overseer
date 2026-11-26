package dev.oseer.run;

import dev.oseer.config.UserConfig;
import dev.oseer.config.Workflow;
import dev.oseer.core.Maps;
import dev.oseer.role.RoleResolver;
import dev.oseer.role.RoleRunner;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Guards every repair dispatch against unpayable budgets and thinned rosters that would leave
 * the repaired candidate without an independent judge.
 */
final class RepairGuard {

    private final WorkflowPlan plan;
    private final UserConfig user;
    private final Workflow workflow;
    private final CallPlan callPlan;
    private final RunBudget budget;
    private final RoleRunner roles;
    private final CandidateWriters candidateWriters;
    private final StageProgress progress;
    private final Map<String, Object> summary;

    RepairGuard(WorkflowPlan plan, RunBudget budget, RoleRunner roles,
                CandidateWriters candidateWriters, StageProgress progress,
                Map<String, Object> summary) {
        this.plan = plan;
        this.user = plan.user();
        this.workflow = plan.workflow();
        this.callPlan = plan.callPlan();
        this.budget = budget;
        this.roles = roles;
        this.candidateWriters = candidateWriters;
        this.progress = progress;
        this.summary = summary;
    }

    void requireReserve(Workflow.Stage stage, int index) {
        String mode = user.policy() == null ? "full" : user.policy().repairReserve();
        int required = callPlan.requiredFor(index, mode);
        int toFinish = callPlan.reserveForRepair(index);
        int remaining = budget.remaining();
        Map<String, Object> reserve = new LinkedHashMap<>();
        reserve.put("at_stage", stage.name());
        reserve.put("repair_reserve", mode);
        reserve.put("calls_required_here", (long) required);
        reserve.put("calls_needed_to_repair", (long) callPlan.repairCost(index));
        reserve.put("calls_needed_to_repair_and_be_judged",
                (long) callPlan.repairAndJudgeCost(index));
        reserve.put("calls_needed_to_repair_and_finish", (long) toFinish);
        reserve.put("calls_remaining", (long) remaining);
        reserve.put("calls_after_this_stage", (long) callPlan.callsAfter(index));
        reserve.put("cap", budget.maxRuns());
        if (remaining >= required) {
            if (remaining < toFinish) {
                reserve.put("will_finish", false);
                summary.put("budget_reserve", reserve);
                progress.line("      repair_reserve=" + mode + ": the remaining " + remaining
                        + " call(s) cover this repair and a judgement of it, but not the "
                        + callPlan.callsAfter(index) + " stage(s) after it; this run will "
                        + "stop with the chain unfinished");
            }
            return;
        }
        reserve.put("will_finish", false);
        summary.put("budget_reserve", reserve);
        summary.put("resolution", "The remaining " + remaining + " vendor call(s) do not "
                + "meet the repair reserve this policy requires (" + mode + ", needing "
                + required + "). Raise budgets.max_role_runs to at least "
                + (budget.chainRuns() + toFinish) + " and continue this run — the verdicts "
                + "already reached on this tree are kept, because a change to the call "
                + "ceiling is not a change to what the work is judged by."
                + ("full".equals(mode)
                    ? " Or set budget.repair_reserve: partial in policy.yaml to allow paid "
                      + "progress that this run cannot finish."
                    : ""));
        progress.line("      repair_reserve=" + mode + ": the remaining " + remaining
                + " call(s) do not meet the reserve of " + required + " this repair needs");
        throw new StopException("budget_insufficient_to_finish");
    }

    void requireJudgesRemain(Workflow.Stage stage, int index) {
        String writer = candidateWriters.vendorNamesOrNull();
        List<Workflow.Stage> needed = new ArrayList<>();
        for (Workflow.Stage earlier : workflow.recheckBefore(index)) {
            if (earlier.kind() == Workflow.Kind.ROLE && plan.skipReason(earlier) == null) {
                needed.add(earlier);
            }
        }
        if (stage.kind() == Workflow.Kind.ROLE) needed.add(stage);
        for (int position = index + 1; position < workflow.stages().size(); position++) {
            Workflow.Stage later = workflow.stages().get(position);
            if (later.kind() == Workflow.Kind.ROLE && plan.skipReason(later) == null) needed.add(later);
        }
        if (!roles.canFill(user, stage.name() + "/fix", stage.fixWith(),
                RoleResolver.Writers.NONE, RoleRunner.UNSTAGED)) {
            throw unfillable(stage.fixWith(), stage.name(), "the repair itself", null);
        }
        for (Workflow.Stage judge : needed) {
            RoleResolver.Writers avoid = "implementer".equals(judge.role())
                    ? RoleResolver.Writers.NONE : candidateWriters.readersAvoid();
            if (roles.canFill(user, judge.name(), judge.role(), avoid,
                    workflow.rotationPositionOf(judge))) {
                continue;
            }
            throw unfillable(judge.role(), stage.name(), judge.name(),
                    "implementer".equals(judge.role()) ? null : writer);
        }
    }

    boolean optionalRepairAffordable(Workflow.Stage stage, int index) {
        String mode = user.policy() == null ? "full" : user.policy().repairReserve();
        String skipped = null;
        if (budget.remaining() < callPlan.requiredFor(index, mode) || !budget.hasRoom()) {
            skipped = "budget";
        } else {
            Object priorGap = summary.get("unavailable_role");
            Object priorResolution = summary.get("resolution");
            try {
                requireJudgesRemain(stage, index);
            } catch (StopException noJudge) {
                if (priorGap == null) summary.remove("unavailable_role");
                else summary.put("unavailable_role", priorGap);
                if (priorResolution == null) summary.remove("resolution");
                else summary.put("resolution", priorResolution);
                skipped = "no_independent_judge";
            }
        }
        if (skipped == null) return true;
        List<Object> notes = new ArrayList<>(Maps.listOf(summary.get("optional_repairs_skipped")));
        notes.add(Map.of("stage", stage.name(), "reason", skipped));
        summary.put("optional_repairs_skipped", notes);
        progress.line("      the " + stage.name() + " findings left open are P2/P3 and the "
                + ("budget".equals(skipped) ? "remaining budget" : "roster")
                + " cannot pay for and judge a repair; they go to the gate as listed findings");
        return false;
    }

    private StopException unfillable(String role, String at, String forStage, String avoid) {
        Map<String, Object> gap = new LinkedHashMap<>();
        gap.put("role", role);
        gap.put("needed_for", forStage);
        gap.put("blocked_at", at);
        gap.put("must_differ_from_vendor", avoid);
        gap.put("exhausted_profiles", List.copyOf(roles.exhaustedProfiles()));
        summary.put("unavailable_role", gap);
        summary.put("resolution", "Repairing here would produce a candidate that '" + forStage
                + "' could not then judge: no profile can fill role '" + role + "'"
                + (avoid == null ? "" : " that differs from every vendor which wrote this code ("
                    + avoid + ")")
                + ". Add a profile from another vendor, or wait for the quota window named "
                + "in the vendor message, then continue this run.");
        progress.line("      nothing left can fill " + role + " for " + forStage
                + "; stopping before the repair rather than after it");
        return new StopException("independent_review_unavailable");
    }
}
