package dev.oseer.run;

import dev.oseer.config.Profile;
import dev.oseer.config.TaskSpec;
import dev.oseer.config.UserConfig;
import dev.oseer.config.Workflow;
import dev.oseer.execution.ModelCheck;
import dev.oseer.json.Json;
import dev.oseer.ledger.EvidenceLedger;
import dev.oseer.role.RoleResolver;
import dev.oseer.role.RoleRunner;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.oseer.run.WorkflowAdmission.initialPreviewWriters;
import static dev.oseer.run.WorkflowAdmission.judgesCandidate;
import static dev.oseer.run.WorkflowAdmission.skipReason;
import static dev.oseer.run.WorkflowAdmission.withPreviewWriter;

/**
 * Executes pre-dispatch model/authentication readiness checks for every active stage profile
 * and its roster alternatives, recording standby fallback coverage when applicable.
 */
final class LoopReadinessCheck {

    private LoopReadinessCheck() {}

    /** @return {@code true} if the run may proceed; {@code false} if stopped with {@code model_check_failed}. */
    static boolean verify(
            Path root,
            UserConfig user,
            Workflow workflow,
            TaskSpec.ResolvedTask task,
            boolean reviewByRisk,
            boolean selectModels,
            RoleRunner roles,
            RunReadiness readiness,
            List<Map<String, Object>> effortWarnings,
            EvidenceLedger ledger,
            Progress progress,
            Map<String, Object> summary) throws Exception {
        List<Profile> checks = new ArrayList<>();
        Set<String> selected = new LinkedHashSet<>();
        Set<String> pinned = new LinkedHashSet<>();
        Map<String, RoleResolver.Writers> judgedByRole = new java.util.HashMap<>();
        RoleResolver.Writers wouldWrite = initialPreviewWriters(task);
        for (Workflow.Stage stage : workflow.stages()) {
            if (stage.kind() != Workflow.Kind.ROLE
                    || skipReason(stage, user, task, reviewByRisk) != null) continue;
            RoleResolver.Writers judgedBy = judgesCandidate(stage, task)
                    ? wouldWrite : RoleResolver.Writers.NONE;
            judgedByRole.put(stage.role(), judgedBy);
            Profile chosen = roles.peek(root, user, stage.name(), stage.role(),
                    judgedBy, workflow.rotationPositionOf(stage));
            if (chosen != null) {
                checks.add(chosen);
                selected.add(chosen.name());
                if (roles.pinnedByOperator(stage.name(), stage.role())) pinned.add(chosen.name());
                wouldWrite = withPreviewWriter(wouldWrite, chosen);
            }
            if (stage.fixWith() != null && !task.reviewOnly()) {
                Profile fixer = roles.peek(root, user, stage.name() + "/fix", stage.fixWith(),
                        RoleResolver.Writers.NONE, RoleRunner.UNSTAGED);
                if (fixer != null) {
                    checks.add(fixer);
                    selected.add(fixer.name());
                }
                addAlternatives(user, roles, stage.fixWith(), fixer, selectModels, checks);
            }
            addAlternatives(user, roles, stage.role(), chosen, selectModels, checks);
        }

        Map<String, Object> checked = readiness.check(
                user, root, checks, task.budget().strictCostCap(), progress::line);
        if (!effortWarnings.isEmpty()) {
            checked = new LinkedHashMap<>(checked);
            checked.put("effort_warnings", effortWarnings);
        }
        summary.put("model_check", checked);
        ModelCheck.atomicWrite(ledger.runDirectory().resolve("model-check.json"), Json.write(checked));
        var standby = Boolean.TRUE.equals(checked.get("ok"))
                ? null : ModelCheck.standbyReadiness(checked, user.policy(), selected, Set.of(), pinned,
                        (role, from, to) -> {
                            // What the loop itself would accept when the quota stops the call.
                            Profile source = user.profiles().get(from);
                            Profile target = user.profiles().get(to);
                            var spec = user.policy().roles().get(role);
                            if (target == null || spec == null || !target.verified() || !role.equals(target.role())) return false;
                            if (!dev.oseer.role.RoleFailoverPolicy.admitsSwitch(user.policy(), source, target)) return false;
                            RoleResolver.Writers writers = judgedByRole.getOrDefault(role, RoleResolver.Writers.NONE);
                            return !RoleResolver.assuranceOf(spec, target, user.profiles(), writers).startsWith("refused:");
                        });
        if (standby != null) {
            RunReadiness.narrateStandbys(standby, progress::line);
            if (!standby.covered().isEmpty()) {
                summary.put("model_check_covered_by_fallback", standby.covered());
            }
            if (!standby.unavailable().isEmpty()) {
                summary.put("model_check_unavailable_standbys", standby.unavailable());
            }
            return true;
        }
        if (!Boolean.TRUE.equals(checked.get("ok"))) {
            progress.line("check stopped the run; restore authentication/model access and check again");
            return false;
        }
        return true;
    }

    private static void addAlternatives(UserConfig user, RoleRunner roles, String role,
                                        Profile primary, boolean selectModels, List<Profile> checks) {
        if (selectModels || user.policy() == null) return;
        var spec = user.policy().roles().get(role);
        if (spec == null) return;
        for (String name : spec.profiles()) {
            Profile alternative = user.profiles().get(name);
            if (alternative != null
                    && !roles.excludedForRouting(alternative.name())
                    && alternative.verified()
                    && alternative.role().equals(role)
                    && (primary == null || !alternative.name().equals(primary.name()))) {
                checks.add(alternative);
            }
        }
    }
}
