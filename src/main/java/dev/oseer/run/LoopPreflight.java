package dev.oseer.run;

import dev.oseer.config.ConfigLoader;
import dev.oseer.config.OverseerTree;
import dev.oseer.config.RunOverride;
import dev.oseer.config.TaskSpec;
import dev.oseer.config.UserConfig;
import dev.oseer.config.Workflow;
import dev.oseer.gate.VisualQaRunner;
import dev.oseer.git.GitRepository;
import dev.oseer.process.ProcessRunner;
import dev.oseer.role.RoleResolver;
import dev.oseer.role.RoleRunner;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static dev.oseer.run.WorkflowAdmission.judgeGap;
import static dev.oseer.run.WorkflowAdmission.overlayGap;
import static dev.oseer.run.WorkflowAdmission.readerGap;
import static dev.oseer.run.WorkflowAdmission.strictBounds;
import static dev.oseer.run.WorkflowAdmission.strictCapGap;
import static dev.oseer.run.WorkflowAdmission.toolingGap;

/**
 * Runs deterministic pre-dispatch admission checks for {@link TaskLoop} before any vendor is paid:
 * out-of-scope dirty paths, visual QA contract syntax, strict cost cap bounds, policy parse state,
 * run overrides, read-only judges, tooling/MCP files, and reader independence.
 */
final class LoopPreflight {

    private LoopPreflight() {}

    static Optional<String> check(
            ProcessRunner processes,
            GitRepository git,
            ConfigLoader.Loaded loaded,
            UserConfig user,
            Workflow workflow,
            TaskSpec.ResolvedTask task,
            String diffBaseCommit,
            boolean reviewByRisk,
            boolean dryRun,
            boolean selectModels,
            boolean routingAvailable,
            RoleRunner roles,
            RunOverride overlay,
            Set<String> bootstrapStages,
            Map<String, String> authorizedFailover,
            RunBudget budget,
            Progress progress,
            Map<String, Object> summary) throws Exception {
        Path root = loaded.root();

        List<String> alreadyOutside = git.outsideScope(
                OverseerTree.sourcePaths(git.changedPaths(diffBaseCommit)), task.scopePaths());
        if (!alreadyOutside.isEmpty()) {
            summary.put("preexisting_violations", alreadyOutside);
            summary.put("resolution", "these paths were already changed before this run started "
                    + "and are outside the task's scope " + task.scopePaths() + ": "
                    + RunNarration.namedPaths(alreadyOutside) + ". Revert them, "
                    + "commit them, or widen the scope — an implementer cannot touch them.");
            if (!dryRun) return Optional.of("preflight_outside_scope");
            summary.put("would_stop", "preflight_outside_scope");
        }

        String scenarioProblem = new VisualQaRunner(processes).contractProblem(loaded);
        if (scenarioProblem != null) {
            summary.put("resolution", scenarioProblem);
            if (!dryRun) return Optional.of("visual_qa_contract_invalid");
            summary.put("would_stop", "visual_qa_contract_invalid");
        }

        if (task.budget().strictCostCap()) {
            Map<String, Object> unbounded = strictCapGap(workflow, user, task, reviewByRisk,
                    overlay, authorizedFailover);
            if (unbounded != null) {
                summary.put("cost_cap", "strict");
                summary.put("cost_cap_gap", unbounded);
                summary.put("resolution", String.valueOf(unbounded.get("message")));
                if (!dryRun) return Optional.of("cost_cap_unenforceable");
                summary.putIfAbsent("would_stop", "cost_cap_unenforceable");
            } else {
                summary.put("cost_cap", "strict");
                budget.strictBounds(strictBounds(workflow, user, task, reviewByRisk,
                        overlay, authorizedFailover));
            }
        }

        if (user.policyPresent() && user.policy() == null) {
            String problem = user.problems() == null ? null : user.problems().get("policy.yaml");
            summary.put("policy_problem", problem);
            summary.put("resolution", "policy.yaml does not parse: " + problem + ". Fix the file "
                    + "(oseer doctor and oseer roster both list the problem) before anything "
                    + "is dispatched; the built-in chain is not a substitute for a policy you wrote.");
            progress.line("      policy.yaml does not parse: " + problem);
            progress.line("      stopping before the first dispatch rather than running the "
                    + "built-in chain over it");
            return Optional.of("policy_invalid");
        }

        Optional<String> gapStop = checkGap(
                overlayGap(root, workflow, user, task, reviewByRisk, roles, overlay, bootstrapStages),
                "run_override_invalid", dryRun, progress, summary);
        if (gapStop.isPresent()) return gapStop;

        gapStop = checkGap(
                judgeGap(workflow, user, task, reviewByRisk, roles),
                RoleResolver.JUDGE_NOT_READ_ONLY, dryRun, progress, summary);
        if (gapStop.isPresent()) return gapStop;

        Map<String, Object> tooling = toolingGap(root, workflow, user, task, reviewByRisk, roles);
        if (tooling != null) {
            String stopReason = String.valueOf(tooling.get("stop_reason"));
            gapStop = checkGap(tooling, stopReason, dryRun, progress, summary);
            if (gapStop.isPresent()) return gapStop;
        }

        Map<String, Object> reader = selectModels && !task.reviewOnly()
                ? null : readerGap(root, workflow, user, task, reviewByRisk, roles, overlay);
        // A hard stop already recorded (scope, contract, cap) stays a refusal. An
        // independence gap the live router can still pair differently is only a warning.
        if (reader != null && dryRun && routingAvailable && summary.get("would_stop") == null
                && WorkflowAdmission.routingCanResolveReaderGap(
                        root, workflow, user, task, reviewByRisk, roles, overlay)) {
            summary.put("routing_warning", "independent_review_unavailable");
            summary.put("resolution", String.valueOf(reader.get("message")));
            progress.line("      " + reader.get("message"));
            progress.line("      live routing may still pair another writer and reader");
            return Optional.empty();
        }
        return checkGap(reader, "independent_review_unavailable", dryRun, progress, summary);
    }

    private static Optional<String> checkGap(Map<String, Object> gap, String stopReason,
                                             boolean dryRun, Progress progress,
                                             Map<String, Object> summary) {
        if (gap == null) return Optional.empty();
        summary.put("unavailable_role", gap);
        summary.put("resolution", String.valueOf(gap.get("message")));
        progress.line("      " + gap.get("message"));
        progress.line("      stopping before the first dispatch rather than after it");
        if (!dryRun) return Optional.of(stopReason);
        summary.putIfAbsent("would_stop", stopReason);
        return Optional.empty();
    }
}
