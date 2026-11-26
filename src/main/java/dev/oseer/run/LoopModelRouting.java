package dev.oseer.run;

import dev.oseer.config.Profile;
import dev.oseer.config.RunOverride;
import dev.oseer.config.TaskSpec;
import dev.oseer.config.UserConfig;
import dev.oseer.config.Workflow;
import dev.oseer.execution.ModelCheck;
import dev.oseer.json.Json;
import dev.oseer.ledger.EvidenceLedger;
import dev.oseer.role.RoleResolver;
import dev.oseer.role.RoleRunner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static dev.oseer.run.WorkflowAdmission.readerGap;
import static dev.oseer.run.WorkflowAdmission.skipReason;
import static dev.oseer.run.WorkflowPreview.cast;

/**
 * Coordinates optional Jev model selection and task routing before workflow execution,
 * keeping explicit operator overrides authoritative and validating final cast admissibility.
 */
final class LoopModelRouting {

    record Result(
            RunOverride overlay,
            List<Map<String, Object>> cast,
            List<Map<String, Object>> effortWarnings,
            String stopReason) {}

    private LoopModelRouting() {}

    static RunOverride priorModelSelection(Path root, String runId, UserConfig user) throws IOException {
        Path file = root.resolve(".oseer/runs").resolve(runId).resolve("task-run.json");
        if (!Files.isRegularFile(file) || user == null || user.policy() == null) return RunOverride.NONE;
        Map<String, Object> summary = Json.parseObject(Files.readString(file));
        Object raw = summary.get("model_selection_override");
        if (!(raw instanceof Map<?, ?> map) || !(map.get("profile") instanceof Map<?, ?> pins)) {
            return RunOverride.NONE;
        }
        Map<String, String> allowed = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : pins.entrySet()) {
            String stage = String.valueOf(entry.getKey());
            String name = String.valueOf(entry.getValue());
            Workflow.Stage definition = user.policy().workflow().stages().stream()
                    .filter(s -> s.name().equals(stage)).findFirst().orElse(null);
            if (definition == null || definition.role() == null) return RunOverride.NONE;
            var roster = user.policy().roles().get(definition.role());
            if (roster == null || !roster.profiles().contains(name)) return RunOverride.NONE;
            allowed.put(stage, name);
        }
        return new RunOverride(allowed, Map.of(), Map.of());
    }

    static Result apply(
            Path root,
            UserConfig user,
            Workflow workflow,
            TaskSpec.ResolvedTask task,
            boolean reviewByRisk,
            boolean selectModels,
            TaskRouting taskRouting,
            RunReadiness readiness,
            RoleRunner roles,
            RunOverride initialOverlay,
            RunOverride inheritedSelection,
            TaskLoop.Continuation carried,
            List<Map<String, Object>> initialCast,
            EvidenceLedger ledger,
            Progress progress,
            Map<String, Object> summary) throws Exception {
        RunOverride overlay = initialOverlay;
        List<Map<String, Object>> currentCast = initialCast;
        List<Map<String, Object>> effortWarnings = List.of();

        List<TaskRouting.Target> targets = new ArrayList<>();
        RunOverride configuredSelection = RunOverride.NONE;
        if (selectModels) {
            List<Workflow.Stage> active = new ArrayList<>();
            for (Workflow.Stage stage : workflow.stages()) {
                if (stage.kind() == Workflow.Kind.ROLE
                        && skipReason(stage, user, task, reviewByRisk) == null) {
                    active.add(stage);
                }
            }
            var prepared = ModelRoutingPlan.prepare(root, user, task, active, workflow, roles,
                    overlay, readiness, progress::line,
                    carried.continuesRun() ? carried.fromRunId() : null);
            summary.put("model_selection_checks", prepared.checks());
            if (prepared.gap() != null) {
                summary.put("unavailable_role", prepared.gap());
                return new Result(overlay, currentCast, effortWarnings, "model_selection_unavailable");
            }
            targets.addAll(prepared.targets());
            Map<String, String> defaults = new LinkedHashMap<>();
            for (TaskRouting.Target target : targets) {
                defaults.put(target.stage(), target.profile().name());
            }
            configuredSelection = new RunOverride(defaults, Map.of(), Map.of());
        } else {
            for (Workflow.Stage stage : workflow.stages()) {
                if (stage.kind() != Workflow.Kind.ROLE
                        || skipReason(stage, user, task, reviewByRisk) != null) continue;
                Profile selected = roles.peek(root, user, stage.name(), stage.role(),
                        RoleResolver.Writers.NONE, workflow.rotationPositionOf(stage));
                if (selected != null) {
                    targets.add(new TaskRouting.Target(stage.name(), stage.role(), selected));
                }
            }
        }

        TaskRouting.Result routed = taskRouting.route(user, root, task, targets, progress::line);
        Map<String, Object> routeReport = new LinkedHashMap<>(routed.report());
        boolean profileAdvice = routed.overrides().toMap().get("profile") instanceof Map<?, ?> pins
                && !pins.isEmpty();
        boolean rejected = selectModels
                ? !ModelRoutingPlan.permitted(routed.overrides(), targets, overlay, user, task)
                : profileAdvice;
        if (rejected) {
            routeReport.put("model_selection_rejected", "final_cast_not_admissible");
            routeReport.put("applied_profiles", Map.of());
            routeReport.put("applied_efforts", Map.of());
            routed = new TaskRouting.Result(RunOverride.NONE, routeReport);
        }

        if (!routed.overrides().isEmpty() || !configuredSelection.isEmpty()) {
            overlay = configuredSelection.merged(routed.overrides()).merged(overlay)
                    .withWriterFixes(workflow);
            overlay.pin(roles);
            roles.overlay(overlay);
            currentCast = cast(root, workflow, user, task, reviewByRisk, roles, overlay);
            summary.put("cast", currentCast);
            Map<String, Object> effective = new LinkedHashMap<>();
            for (Map<String, Object> row : currentCast) {
                if (row.get("effort") != null) {
                    effective.put(String.valueOf(row.get("stage")), row.get("effort"));
                }
            }
            routeReport.put("effective_efforts", effective);
            routeReport.put("operator_overrides_take_precedence", true);
            Object suggested = routeReport.get("applied_efforts");
            routeReport.put("suggested_efforts", suggested);
            Map<String, Object> applied = new LinkedHashMap<>();
            if (suggested instanceof Map<?, ?> levels) {
                for (Map.Entry<?, ?> entry : levels.entrySet()) {
                    if (Objects.equals(effective.get(entry.getKey()), entry.getValue())) {
                        applied.put(String.valueOf(entry.getKey()), entry.getValue());
                    }
                }
            }
            routeReport.put("applied_efforts", applied);
        }

        currentCast = cast(root, workflow, user, task, reviewByRisk, roles, overlay);
        summary.put("cast", currentCast);
        Map<String, Object> effectiveProfiles = new LinkedHashMap<>();
        for (Map<String, Object> row : currentCast) {
            if (row.get("profile") != null) {
                effectiveProfiles.put(String.valueOf(row.get("stage")), row.get("profile"));
            }
        }
        Object suggestions = routeReport.get("suggested_profiles");
        if (suggestions == null) {
            suggestions = routeReport.getOrDefault("applied_profiles", Map.of());
        }
        routeReport.put("suggested_profiles", suggestions);
        routeReport.put("effective_profiles", effectiveProfiles);
        Map<String, Object> appliedProfiles = new LinkedHashMap<>();
        if (suggestions instanceof Map<?, ?> proposed) {
            for (Map.Entry<?, ?> entry : proposed.entrySet()) {
                if (Objects.equals(entry.getValue(), effectiveProfiles.get(entry.getKey()))) {
                    appliedProfiles.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }
        }
        routeReport.put("applied_profiles", appliedProfiles);
        if (selectModels) {
            summary.put("model_selection_override", Map.of("profile", effectiveProfiles));
            if (!inheritedSelection.isEmpty()) {
                routeReport.put("selection_reused_from", carried.fromRunId());
            }
        }

        Object appliedNow = routeReport.get("applied_efforts");
        effortWarnings = TaskRouting.keptWarnings(routeReport.get("effort_warnings"),
                appliedNow instanceof Map<?, ?> map ? map : Map.of());
        routeReport.put("effort_warnings", effortWarnings);
        if (!effortWarnings.isEmpty()) summary.put("effort_warnings", effortWarnings);
        summary.put("task_routing", routeReport);
        ModelCheck.atomicWrite(ledger.runDirectory().resolve("task-routing.json"), Json.write(routeReport));

        if (selectModels && !ModelRoutingPlan.permitted(RunOverride.NONE, targets, overlay, user, task)) {
            summary.put("unavailable_role", Map.of("code", "final_cast_not_admissible"));
            return new Result(overlay, currentCast, effortWarnings, "independent_review_unavailable");
        }
        if (selectModels) {
            Map<String, Object> finalGap = readerGap(root, workflow, user, task, reviewByRisk, roles);
            if (finalGap != null) {
                summary.put("unavailable_role", finalGap);
                return new Result(overlay, currentCast, effortWarnings, "independent_review_unavailable");
            }
        }
        return new Result(overlay, currentCast, effortWarnings, null);
    }
}
