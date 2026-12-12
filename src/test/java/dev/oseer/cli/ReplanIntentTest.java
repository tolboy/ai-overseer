package dev.oseer.cli;

import dev.oseer.approval.HumanDecision;
import dev.oseer.config.ModelDeveloper;
import dev.oseer.config.RunOverride;
import dev.oseer.json.Json;
import dev.oseer.run.PlanIntent;
import dev.oseer.run.PlannerDrafts;
import dev.oseer.run.TaskLoop;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * What a stop has to remember for the next answer to be on the person's terms: plan only, the
 * limits, the reviewers and the models (PR #70 review), and what a forwarded pin, a planner's
 * own draft and an effort-suffixed model name mean.
 */
public final class ReplanIntentTest implements Suite {
    @Override public String name() { return "replan-intent"; }

    private static HumanDecision resolved(HumanDecision.Kind kind, String reason, String decision) {
        Instant now = Instant.parse("2026-12-12T10:00:00Z");
        return new HumanDecision(HumanDecision.SCHEMA_VERSION, "run-1", "task-1", HumanDecision.State.RESOLVED,
                kind, reason, kind.optionsFor(reason), now, now, "task-run.json", "fp", decision, "test", null);
    }

    @Override public void run(Check check) throws Exception {
        RunOverride chosen = RunOverride.fromArgs(new String[] {"--use", "prepare=grok-plan"});
        PlanIntent intent = new PlanIntent(true, "quick", 2L, 1.0, 3, chosen);
        PlanIntent back = PlanIntent.fromSummary(Map.of(PlanIntent.KEY, Json.parseObject(Json.write(intent.toMap()))));
        check.that("a stop's intent reads back as it was written", back != null && back.draftOnly()
                && "quick".equals(back.mode()) && back.maxRoleRuns() == 2L && back.maxCostUsd() == 1.0
                && back.reviewers() == 3 && "grok-plan".equals(back.override().pinnedProfile("prepare")));
        check.that("a stop from before intents were kept has none", PlanIntent.fromSummary(Map.of()) == null);

        String[] supervised = {"do", "--goal", "x", "--use", "prepare=grok-plan", "--use", "review=claude-review",
                "--effort", "plan-review=high"};
        List<String> retried = List.of(DecisionSupervisor.forwarded(supervised,
                resolved(HumanDecision.Kind.FAILURE, "role_stalled", "retry")));
        check.that("a retry does not inherit the pins of the planning that already happened",
                !retried.contains("prepare=grok-plan") && !retried.contains("plan-review=high"));
        check.that("but keeps the pins of the stages it runs", retried.contains("review=claude-review"));
        check.eq("a replan keeps them all", List.of(supervised), List.of(DecisionSupervisor.forwarded(supervised,
                resolved(HumanDecision.Kind.PREPARATION, "role_stalled", "replan"))));

        Path project = Files.createTempDirectory("oseer-replan-intent-");
        Path stop = project.resolve(".oseer/runs/run-1/task-run.json");
        Files.createDirectories(stop.getParent());
        Files.writeString(stop, Json.write(Map.of(PlanIntent.KEY, intent.toMap())));
        Path home = Files.createTempDirectory("oseer-replan-intent-home-");
        new dev.oseer.config.UserSetup().run(home);
        var user = dev.oseer.config.UserConfig.load(home);
        var restored = RunCommand.reviewers(user, new String[0], project, "run-1");
        check.eq("answering a preparation stop restores the reviewer count it was asked for", 3,
                dev.oseer.config.UserConfig.reviewersIn(restored.policy().workflow().toList()));

        Path task = project.resolve(".oseer/tasks/task-1.yaml");
        Files.createDirectories(task.getParent());
        Files.writeString(task, "version: 1\nid: task-1\n");
        check.that("a contract no planner recorded is the person's", !PlannerDrafts.unedited(project, "task-1"));
        String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(Files.readAllBytes(task)));
        Path note = project.resolve(".oseer/runs/run-0/planner-draft.json");
        Files.createDirectories(note.getParent());
        Files.writeString(note, Json.write(Map.of("task_id", "task-1", "sha256", digest)));
        check.that("the planner's own untouched draft may be planned again", PlannerDrafts.unedited(project, "task-1"));
        Files.writeString(task, "version: 1\nid: task-1\n# my edit\n");
        check.that("an edited draft is the person's again", !PlannerDrafts.unedited(project, "task-1"));

        check.that("an Antigravity effort suffix does not make a different model",
                ModelDeveloper.samePeerModel("gemini-4-neon-high", "gemini-4-neon-medium"));
        check.that("a different model still is one", !ModelDeveloper.samePeerModel("gemini-4-neon-high", "gemini-4-pro-high"));

        check.that("a gate that could not read the tree said nothing about the work",
                !TaskLoop.isAboutTheWork("acceptance_source_unverifiable"));
    }
}
