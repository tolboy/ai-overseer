package dev.oseer.run;

import dev.oseer.config.ConfigLoader;
import dev.oseer.config.PlannerDraft;
import dev.oseer.config.ProjectConfig;
import dev.oseer.config.TaskDraft;
import dev.oseer.config.TaskSpec;
import dev.oseer.config.UserConfig;
import dev.oseer.config.Workflow;
import dev.oseer.core.OseerLog;
import dev.oseer.json.Json;
import dev.oseer.ledger.EvidenceLedger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;

/**
 * Builds synthetic bootstrap task definitions and Markdown context briefings for planner,
 * amendment, plan-review, and redraft dispatches in {@link Preparation}.
 */
final class PreparationContextBuilder {

    private static final OseerLog LOG = OseerLog.of(PreparationContextBuilder.class);

    private PreparationContextBuilder() {}

    static Preparation.PlannerLimits plannerLimits(Path root, ProjectConfig project, String taskId) {
        Path contract = root.resolve(".oseer/tasks").resolve(taskId + ".yaml");
        if (Files.isRegularFile(contract)) {
            try {
                TaskSpec existing = TaskSpec.parse(
                        Files.readString(contract, StandardCharsets.UTF_8), contract.toString());
                TaskSpec.ResolvedTask resolved = existing.resolve(project, contract.toString());
                return new Preparation.PlannerLimits(resolved.budget(), resolved.timeoutMinutes());
            } catch (RuntimeException | IOException unreadable) {
                LOG.debug("Ignoring unreadable task contract when computing planner limits for " + taskId,
                        unreadable);
            }
        }
        return new Preparation.PlannerLimits(new TaskSpec.Budget(1, 1.0), project.defaultTimeoutMinutes());
    }

    static ConfigLoader.Loaded bootstrap(Path root, ProjectConfig project, String taskId,
                                         String goal, String scope, String risk) {
        List<String> paths = project.scopes().getOrDefault(scope, List.of());
        Preparation.PlannerLimits limits = plannerLimits(root, project, taskId);
        TaskSpec.ResolvedTask resolved = new TaskSpec.ResolvedTask(
                taskId,
                goal,
                List.of(),
                risk,
                project.baseRef(),
                List.copyOf(paths),
                List.of(),
                List.of(),
                new TaskSpec.Authority(false, false, false),
                new TaskSpec.VisualQa(false, List.of(), null, null),
                limits.budget(),
                0L,
                limits.timeoutMinutes());
        TaskSpec spec = TaskSpec.parse("version: 1\n"
                + "id: " + taskId + "\n"
                + "goal: " + TaskDraft.quote(goal) + "\n"
                + "risk: " + risk + "\n"
                + "scope: " + scope + "\n"
                + "visual_qa:\n"
                + "  required: true\n"
                + "  scenarios:\n"
                + "    - \"1280x720: no-console-errors\"\n",
                "planner-bootstrap");
        Path projectFile = root.resolve(".oseer/project.yaml");
        Path taskFile = root.resolve(".oseer/tasks").resolve(taskId + ".yaml");
        return new ConfigLoader.Loaded(root, projectFile, taskFile, project, spec, resolved);
    }

    static Path writeContext(Path root, String runId, String goal, PlannerDraft.Access granted,
                             ProjectConfig project) throws Exception {
        Path file = new EvidenceLedger(root, runId).runDirectory()
                .resolve("context").resolve("prepare.md");
        Files.createDirectories(file.getParent());
        Files.writeString(file, bootstrapContext(goal, granted, project), StandardCharsets.UTF_8);
        return file;
    }

    static void appendAmendment(Path context, Preparation.Amendment amendment) throws IOException {
        StringBuilder body = new StringBuilder("\n# This is an amendment to a contract in force, not a new plan\n\n");
        body.append("The task below has been implemented and passed the checks it has. Independent readers of\n"
                + "the candidate found its acceptance too weak to have proved it. Close those gaps, and\n"
                + "only those:\n\n"
                + "- keep `operator_goal`, `scope` and `risk` exactly as in the contract below;\n"
                + "- in `acceptance`, name checks from the list above that would fail if a finding's\n"
                + "  expected behaviour broke; in `visual_qa.scenarios`, add browser scenarios in the\n"
                + "  harness grammar `WxH: <matcher> <assertion> [-> <matcher> <assertion> ...]`, with\n"
                + "  matchers `testid=`, `css=`, `role=`, `text=` and assertions `visible`, `hidden`,\n"
                + "  `click`, `click@x,y`, `focused`, `style=PROPERTY:VALUE` (computed CSS, e.g.\n"
                + "  `css=.lamp.red.on style=background-color:#e53935`), plus `press=KEY` (Escape, Enter, Tab, Space, an\n"
                + "  arrow, or one character; `testid=dialog press=Escape` focuses that element first);\n"
                + "  a `text=` step needs an anchored step (`testid=`, `css=`, `role=`) before it\n"
                + "  in the same scenario, e.g. `1280x720: testid=greeting visible -> text=Hello, World visible`;\n"
                + "- nothing you leave out is removed: Overseer keeps every existing check and scenario and\n"
                + "  adds only what you name that is not there yet; your other fields are not used;\n"
                + "- if a finding cannot be expressed as a named check or a scenario, say so in `summary`.\n"
                + "  Do not invent a scenario the grammar cannot run (a chord, a hover, a drag);\n"
                + "  say that it needs manual verification.\n\n");
        body.append("## The contract as it stands\n\n```yaml\n")
                .append(amendment.before().strip()).append("\n```\n\n");
        body.append("## What the readers found\n\n");
        for (Map<String, Object> gap : amendment.gaps()) {
            body.append("- **").append(gap.get("severity")).append("** [").append(gap.get("category")).append("] ")
                    .append(gap.get("message")).append('\n');
            for (String key : List.of("expected", "actual", "suggestion")) {
                if (gap.get(key) != null) {
                    body.append("  - ").append(key).append(": ").append(gap.get(key)).append('\n');
                }
            }
        }
        Files.writeString(context, body.toString(), StandardCharsets.UTF_8, StandardOpenOption.APPEND);
    }

    static Path writeReviewContext(Path root, String runId, String goal, TaskDraft.Written written,
                                   Map<String, Object> draft, int round, UserConfig user,
                                   ProjectConfig project) throws Exception {
        Path file = new EvidenceLedger(root, runId).runDirectory()
                .resolve("context").resolve("plan-review-" + round + ".md");
        Files.createDirectories(file.getParent());
        StringBuilder body = new StringBuilder();
        body.append("# The compiled contract you are judging\n\n");
        body.append("Operator goal (verbatim)\n: ").append(goal).append("\n\n");
        body.append("Contract file: `").append(written.file()).append("`");
        body.append(written.existed()
                ? " (compiled by the planner; operator blocks such as budgets were carried from the file that was already there)"
                : " (compiled by the planner for this preparation)");
        body.append("\n\n```yaml\n")
                .append(Files.readString(written.file(), StandardCharsets.UTF_8))
                .append("\n```\n\n");
        if (round > 1 && draft != null) {
            body.append("# The planner's redraft JSON, for context only\n\n```json\n")
                    .append(Json.writePretty(draft)).append("\n```\n\n");
        }
        body.append("Judge the contract, not the draft: Overseer compiled the contract from the draft "
                + "and may have refused parts of it. Round ").append(round).append(" of at most 2.\n");
        body.append(judgingStages(written, user, project));
        Files.writeString(file, body.toString(), StandardCharsets.UTF_8);
        return file;
    }

    static Path writeRedraftContext(Path root, String runId, String goal, PlannerDraft.Access granted,
                                    ProjectConfig project, List<Map<String, Object>> blocking,
                                    boolean keepOperatorBlocks) throws Exception {
        Path file = new EvidenceLedger(root, runId).runDirectory()
                .resolve("context").resolve("prepare-redraft.md");
        Files.createDirectories(file.getParent());
        StringBuilder body = new StringBuilder(bootstrapContext(goal, granted, project));
        body.append("\n# A second planner objected to your first draft\n\n");
        body.append(keepOperatorBlocks
                ? "This is your one redraft. The contract file stays, and the blocks a person wrote "
                        + "(budgets, timeout, use) are carried into the compile. A second objection "
                        + "stops for a person. Address each finding below or say in `summary` why it is wrong.\n\n"
                : "The contract compiled from it was discarded. This is your one redraft; a "
                        + "second objection stops for a person. Address each finding below or say in "
                        + "`summary` why it is wrong.\n\n");
        for (Map<String, Object> finding : blocking) {
            body.append("- **").append(finding.get("severity")).append("** [")
                    .append(finding.get("category") == null ? "other" : finding.get("category"))
                    .append("] ").append(finding.get("message")).append('\n');
            body.append("  - expected: ").append(finding.get("expected")).append('\n');
            body.append("  - actual: ").append(finding.get("actual")).append('\n');
            if (finding.get("suggestion") != null) {
                body.append("  - suggestion: ").append(finding.get("suggestion")).append('\n');
            }
        }
        Files.writeString(file, body.toString(), StandardCharsets.UTF_8);
        return file;
    }

    private static String bootstrapContext(String goal, PlannerDraft.Access granted, ProjectConfig project) {
        StringBuilder body = new StringBuilder();
        body.append("# Planner bootstrap\n\n");
        body.append("You are read-only. You have no authority to write or to reach the network.\n");
        body.append("A content fingerprint of the worktree is taken around this call; if anything\n");
        body.append("moves, your draft is discarded as a protocol failure.\n\n");
        body.append("Operator goal (verbatim; carry this into operator_goal, do not replace it)\n");
        body.append(": ").append(goal).append("\n\n");
        body.append("The invocation authorised the following for the *contract you draft*, not for you:\n");
        body.append("- workspace_write: ").append(granted.workspaceWrite()).append('\n');
        body.append("- network: ").append(granted.network()).append('\n');
        body.append("- land: ").append(granted.land()).append('\n');
        body.append("You may request less. You may not request more.\n\n");
        body.append("Named checks in this project (acceptance must name one of these, never a shell string):\n");
        for (Map.Entry<String, List<String>> entry : project.checks().entrySet()) {
            body.append("- `").append(entry.getKey()).append("`: ").append(entry.getValue()).append('\n');
        }
        body.append("\nNamed scopes in this project (scope must be one of these):\n");
        for (Map.Entry<String, List<String>> entry : project.scopes().entrySet()) {
            body.append("- `").append(entry.getKey()).append("`: ").append(entry.getValue()).append('\n');
        }
        return body.toString();
    }

    private static String judgingStages(TaskDraft.Written written, UserConfig user, ProjectConfig project) {
        if (user == null || user.policy() == null) return "";
        Workflow workflow = user.policy().workflow();
        String risk = "medium";
        TaskSpec.ResolvedTask task = null;
        try {
            TaskSpec spec = TaskSpec.parse(Files.readString(written.file(), StandardCharsets.UTF_8),
                    written.file().toString());
            task = spec.resolve(project, written.file().toString());
            if (spec.risk() != null) risk = spec.risk();
        } catch (Exception unreadable) {
            LOG.debug("Unable to resolve drafted contract for judging-stage summary: " + written.file(), unreadable);
            task = null;
        }
        boolean reviewByRisk = user.policy().reviewRequired(risk);
        StringBuilder body = new StringBuilder();
        body.append("\n# Stages that will judge the candidate\n\n");
        body.append("After this contract is accepted, Overseer runs the workflow below. ");
        body.append("A named check is not the only acceptance when a judging stage will run: ");
        body.append("those stages read the candidate and can object to its content.\n\n");
        // review-fix audits the branch with a reviewer whatever the risk table says, so the
        // summary line must not deny the review listed just below it (round-3 follow-up to #67).
        body.append(riskLine(risk, reviewByRisk, task != null && task.auditFirst()));
        for (Workflow.Stage stage : workflow.stages()) {
            if ("implementer".equals(stage.role()) && stage.onFindings() == null
                    && stage.kind() == Workflow.Kind.ROLE) {
                continue;
            }
            String why = stageWillNotRun(stage, user, task, reviewByRisk, risk);
            body.append("- `").append(stage.name()).append("`");
            if (stage.role() != null) body.append(" (").append(stage.role()).append(')');
            body.append(why == null ? " will run" : " will not run (" + why + ")");
            if (stage.onFindings() != null) body.append("; findings route to ").append(stage.onFindings());
            body.append('\n');
        }
        return body.toString();
    }

    /** The summary line above the stage list; agrees with {@code review_required} below it. */
    static String riskLine(String risk, boolean reviewByRisk, boolean auditFirst) {
        return "Risk: " + risk + (reviewByRisk ? " — review is required.\n"
                : auditFirst ? " — review is required by mode review-fix.\n"
                : " — review is not required.\n");
    }

    private static String stageWillNotRun(Workflow.Stage stage, UserConfig user,
                                          TaskSpec.ResolvedTask task, boolean reviewByRisk, String risk) {
        if (stage.kind() == Workflow.Kind.ROLE && (user.policy() == null
                || !user.policy().roles().containsKey(stage.role()))) {
            return "role " + stage.role() + " is not on the roster";
        }
        if (task == null && !stage.when().isEmpty()) return "the contract could not be measured";
        for (String condition : stage.when()) {
            boolean holds = switch (condition) {
                case "review_required" -> reviewByRisk || (task != null && task.auditFirst());
                case "visual_qa_required" -> task != null && task.visualQa().required();
                case "risk_low" -> "low".equals(risk);
                case "risk_medium" -> "medium".equals(risk);
                case "risk_high" -> "high".equals(risk);
                default -> true;
            };
            if (!holds) return "condition " + condition + " is not met";
        }
        return null;
    }
}
