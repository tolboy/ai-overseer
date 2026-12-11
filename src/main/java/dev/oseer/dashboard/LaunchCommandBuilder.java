package dev.oseer.dashboard;

import dev.oseer.approval.HumanDecision;
import dev.oseer.config.TaskDraft;
import dev.oseer.config.TaskSpec;
import dev.oseer.config.UserConfig;
import dev.oseer.config.Workflow;
import dev.oseer.core.Maps;
import dev.oseer.process.ProcessRunner;
import dev.oseer.run.Preparation;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Validates browser form fields and builds safe CLI argv vectors for {@link RunLauncher}.
 */
final class LaunchCommandBuilder {

    record PreviewCommand(List<String> argv, Path goalFile, String goalText, String label, String draftedTask) {}

    record AnswerCommand(String decision, String note, List<List<String>> chain, boolean requiresUnsupervised) {}

    private LaunchCommandBuilder() {}

    static PreviewCommand buildPreview(String kind, Map<String, Object> params, Path project,
                                       String runId, Path scratchDir, Predicate<String> knownTask,
                                       Path home)
            throws RunLauncher.Refused {
        List<String> argv = new ArrayList<>();
        Path goalFile = null;
        String goalText = null;
        String label;
        String draftedTask = null;
        if ("do".equals(kind)) {
            String goal = string(params.get("goal"), "").strip();
            if (goal.isEmpty() || goal.length() > 8000) {
                throw new RunLauncher.Refused(400, "goal_invalid", "describe the goal (up to 8000 characters)");
            }
            String taskId = optional(params, "task_id", RunLauncher.NAME, "task id");
            String scope = optional(params, "scope", RunLauncher.SCOPE, "scope");
            String risk = choice(params, "risk", RunLauncher.RISKS);
            String mode = choice(params, "mode", TaskSpec.DRAFT_MODES);
            String prepare = choice(params, "prepare", RunLauncher.PREPARE);
            goalFile = scratchDir.resolve("goal-" + runId + ".txt");
            goalText = goal;
            argv.addAll(List.of("do", "--goal-file", goalFile.toString(), "--project", project.toString()));
            if (taskId != null) argv.addAll(List.of("--task-id", taskId));
            if (scope != null) argv.addAll(List.of("--scope", scope));
            if (risk != null) argv.addAll(List.of("--risk", risk));
            if (mode != null) argv.addAll(List.of("--mode", mode));
            if (prepare != null) argv.addAll(List.of("--prepare", prepare));
            Long calls = number(params, "max_role_runs", 1, 50);
            if (calls != null) argv.addAll(List.of("--max-role-runs", Long.toString(calls)));
            Double cost = decimal(params, "max_cost_usd", 0, 10000);
            if (cost != null) argv.addAll(List.of("--max-cost-usd", Double.toString(cost)));
            if (flag(params, "draft_only")) argv.add("--draft-only");
            if (flag(params, "in_place")) argv.add("--in-place");
            draftedTask = taskId != null ? taskId : TaskDraft.slug(goal);
            label = "do · " + draftedTask;
        } else if ("run".equals(kind)) {
            String task = optional(params, "task", RunLauncher.NAME, "task");
            if (task == null || !knownTask.test(task)) {
                throw new RunLauncher.Refused(400, "task_unknown", "pick a task contract from .oseer/tasks");
            }
            argv.addAll(List.of("run", project.resolve(".oseer/tasks").resolve(task + ".yaml").toString()));
            String from = optional(params, "continue", RunTimeline.RUN_ID, "run to continue");
            if (from != null) argv.addAll(List.of("--continue", from));
            if (flag(params, "in_place")) argv.add("--in-place");
            label = "run · " + task + (from == null ? "" : " ← " + from);
        } else {
            throw new RunLauncher.Refused(400, "kind_invalid", "kind must be do or run");
        }
        argv.addAll(overrides(params, admittedStages(home, "do".equals(kind))));
        if (flag(params, "no_orca_gate")) argv.add("--no-orca-gate");
        argv.addAll(List.of("--no-wait-for-gate", "--no-decision-page", "--run-id", runId));
        return new PreviewCommand(argv, goalFile, goalText, label, draftedTask);
    }

    static AnswerCommand buildAnswer(Map<String, Object> payload, String runId,
                                     HumanDecision pending, String commandFirst, String nextRunId,
                                     Path home)
            throws RunLauncher.Refused {
        if (!pending.updatedAt().toString().equals(payload.get("expected_updated_at"))) {
            throw new RunLauncher.Refused(409, "stale_decision", "the decision changed; reload it before answering");
        }
        String decision = string(payload.get("decision"), "");
        if (!pending.options().contains(decision)) {
            throw new RunLauncher.Refused(400, "decision_invalid", "choose one of " + pending.options());
        }
        String note = string(payload.get("note"), "").strip();
        if (note.length() > 2000) {
            throw new RunLauncher.Refused(400, "note_invalid", "the note is limited to 2000 characters");
        }
        boolean continues = RunLauncher.CONTINUING.contains(decision)
                || (pending.kind() == HumanDecision.Kind.SUCCESS && "reject".equals(decision) && !note.isEmpty());
        if (continues && !Boolean.TRUE.equals(payload.get("confirm"))) {
            throw new RunLauncher.Refused(400, "confirmation_required", "confirm the continuation; it can pay vendors");
        }

        List<String> approve = new ArrayList<>(List.of("approve", runId, "--decision", decision,
                "--actor", "dashboard-launcher", "--expected-updated-at", pending.updatedAt().toString()));
        if (Set.of("accept", "waive").contains(decision) && pending.expiredAt(Instant.now())) {
            if (!flag(payload, "acknowledge_expired")) {
                throw new RunLauncher.Refused(409, "gate_expired",
                        "the gate expired; confirm that its evidence is still current");
            }
            approve.add("--acknowledge-expired");
        }
        String finding = string(payload.get("finding"), "").trim();
        if ("waive".equals(decision) && finding.isEmpty()) {
            throw new RunLauncher.Refused(400, "finding_invalid", "name the contract-gap finding to waive");
        }
        if (!finding.isEmpty()) {
            if (finding.length() > 80 || finding.indexOf('\0') != -1 || finding.startsWith("--")) {
                throw new RunLauncher.Refused(400, "finding_invalid",
                        "name a valid finding id of at most 80 characters");
            }
            approve.addAll(List.of("--finding", ProcessRunner.argument(commandFirst, finding)));
        }

        List<List<String>> chain = new ArrayList<>();
        chain.add(approve);
        boolean startsInApprove = Set.of("advance", "apply", "replan", "proceed", "advance-to-gates")
                .contains(decision);
        if (!startsInApprove) approve.add("--no-start");
        boolean requiresUnsupervised = false;
        if (continues) {
            Map<String, Object> params = Maps.copyMap(payload.get("params"));
            approve.add("--start-unless-waiting");
            List<String> stageOverrides = overrides(params, admittedStages(home, "replan".equals(decision)));
            requiresUnsupervised = !stageOverrides.isEmpty();
            if (flag(params, "no_orca_gate")) stageOverrides.add("--no-orca-gate");
            approve.addAll(stageOverrides);
            if (!startsInApprove) {
                List<String> run = new ArrayList<>(List.of("@continue", pending.taskId(), runId, nextRunId));
                run.addAll(stageOverrides);
                chain.add(run);
            }
        }
        return new AnswerCommand(decision, note, chain, requiresUnsupervised);
    }

    static List<String> buildLand(Map<String, Object> payload, String runId) throws RunLauncher.Refused {
        List<String> argv = new ArrayList<>(List.of("land", runId));
        if (flag(payload, "commit")) argv.add("--commit");
        boolean remote = flag(payload, "push") || flag(payload, "pull_request");
        if (remote && !Boolean.TRUE.equals(payload.get("confirm_remote"))) {
            throw new RunLauncher.Refused(400, "confirmation_required", "confirm the push; it leaves this machine");
        }
        if (flag(payload, "push")) argv.add("--push");
        if (flag(payload, "pull_request")) argv.add("--pull-request");
        return argv;
    }

    /**
     * Stage names the CLI will admit: role stages, plus the bootstrap stages preparation
     * overlays. Machine gates and the browser harness have no profile to pin, and the CLI
     * rejects an overlay that names them. A missing policy uses the built-in chain. A
     * policy file that is present but does not parse fails closed: falling open onto the
     * built-in names would admit a stage the broken file never declared.
     */
    static Set<String> admittedStages(Path home) throws RunLauncher.Refused {
        return admittedStages(home, false);
    }

    /**
     * Bootstrap names are admitted only when this command can run preparation.
     * A workflow role stage that happens to use the same name stays admitted.
     */
    static Set<String> admittedStages(Path home, boolean prepare) throws RunLauncher.Refused {
        UserConfig user;
        try {
            user = home == null ? null : UserConfig.load(home);
        } catch (Exception failed) {
            throw new RunLauncher.Refused(400, "stages_unreadable", "the workflow stages could not be read");
        }
        if (user != null && user.policyPresent() && user.policy() == null) {
            throw new RunLauncher.Refused(400, "stages_unreadable",
                    "policy.yaml is present but does not parse, so stage names cannot be admitted");
        }
        Workflow workflow = user == null || user.policy() == null
                ? Workflow.builtIn() : user.policy().workflow();
        Set<String> names = new LinkedHashSet<>();
        if (workflow != null) {
            for (Workflow.Stage stage : workflow.stages()) {
                if (stage.kind() != Workflow.Kind.ROLE) continue;
                if (stage.name() != null && !stage.name().isBlank()) names.add(stage.name());
            }
        }
        if (prepare) {
            names.add(Preparation.STAGE_PREPARE);
            if (Preparation.reviewsPlans(user)) names.add(Preparation.STAGE_PLAN_REVIEW);
        }
        return names;
    }

    static List<String> overrides(Map<String, Object> params, Set<String> stages) throws RunLauncher.Refused {
        List<String> argv = new ArrayList<>();
        Set<String> allowedStages = stages == null ? Set.of() : stages;
        for (String[] spec : new String[][] {{"use", "--use"}, {"model", "--model"}, {"effort", "--effort"}}) {
            Object raw = params.get(spec[0]);
            if (raw == null) continue;
            if (!(raw instanceof Map<?, ?> map) || map.size() > 12) {
                throw new RunLauncher.Refused(400, spec[0] + "_invalid", spec[0] + " must map stages to values");
            }
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String stage = String.valueOf(entry.getKey());
                String value = entry.getValue() == null ? "" : String.valueOf(entry.getValue()).trim();
                if (value.isEmpty()) continue;
                Pattern allowed = switch (spec[0]) {
                    case "use" -> RunLauncher.NAME;
                    case "model" -> RunLauncher.MODEL;
                    default -> RunLauncher.EFFORT;
                };
                // Membership, not a character class: a configured name may contain '_' or a space.
                // '=' would split the pair. A leading '--' is another flag. One leading dash is
                // a legal stage name: the CLI accepts `--use -review=profile`.
                boolean stageOk = allowedStages.contains(stage) && !stage.isBlank()
                        && stage.indexOf('=') < 0 && stage.indexOf('\0') < 0
                        && stage.indexOf('\n') < 0 && stage.indexOf('\r') < 0
                        && !stage.startsWith("--");
                if (!stageOk || !allowed.matcher(value).matches()) {
                    throw new RunLauncher.Refused(400, spec[0] + "_invalid",
                            spec[0] + " " + stage + "=" + value + " is not a stage and a name");
                }
                argv.addAll(List.of(spec[1], stage + "=" + value));
            }
        }
        return argv;
    }

    static List<String> display(List<String> argv) {
        List<String> shown = new ArrayList<>(List.of("oseer"));
        for (String arg : argv) {
            shown.add(arg.matches("[A-Za-z0-9_./=:@,+-]+") ? arg : "'" + arg.replace("'", "'\\''") + "'");
        }
        return List.of(String.join(" ", shown));
    }

    static List<String> concat(List<String> a, List<String> b) {
        List<String> all = new ArrayList<>(a);
        all.addAll(b);
        return all;
    }

    static String string(Object value, String fallback) {
        return value instanceof String s ? s : fallback;
    }

    static boolean flag(Map<String, Object> params, String key) {
        return Boolean.TRUE.equals(params.get(key));
    }

    static String optional(Map<String, Object> params, String key, Pattern pattern, String what)
            throws RunLauncher.Refused {
        Object raw = params.get(key);
        if (raw == null || (raw instanceof String s && s.isBlank())) return null;
        if (!(raw instanceof String s) || !pattern.matcher(s.trim()).matches()) {
            throw new RunLauncher.Refused(400, key + "_invalid", what + " is not valid");
        }
        return s.trim();
    }

    static String choice(Map<String, Object> params, String key, Set<String> allowed)
            throws RunLauncher.Refused {
        Object raw = params.get(key);
        if (raw == null || (raw instanceof String s && s.isBlank())) return null;
        if (!(raw instanceof String s) || !allowed.contains(s)) {
            throw new RunLauncher.Refused(400, key + "_invalid",
                    key + " must be one of " + new TreeSet<>(allowed));
        }
        return s;
    }

    static Long number(Map<String, Object> params, String key, long min, long max) throws RunLauncher.Refused {
        Object raw = params.get(key);
        if (raw == null || (raw instanceof String s && s.isBlank())) return null;
        try {
            double value = raw instanceof Number n ? n.doubleValue() : Double.parseDouble(String.valueOf(raw));
            if (value != Math.rint(value) || value < min || value > max) throw new NumberFormatException();
            return (long) value;
        } catch (NumberFormatException e) {
            throw new RunLauncher.Refused(400, key + "_invalid", key + " must be a whole number " + min + ".." + max);
        }
    }

    static Double decimal(Map<String, Object> params, String key, double min, double max) throws RunLauncher.Refused {
        Object raw = params.get(key);
        if (raw == null || (raw instanceof String s && s.isBlank())) return null;
        try {
            double value = raw instanceof Number n ? n.doubleValue() : Double.parseDouble(String.valueOf(raw));
            if (Double.isNaN(value) || value < min || value > max) throw new NumberFormatException();
            return value;
        } catch (NumberFormatException e) {
            throw new RunLauncher.Refused(400, key + "_invalid", key + " must be a number " + min + ".." + max);
        }
    }
}
