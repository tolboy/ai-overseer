package dev.oseer.dashboard;

import dev.oseer.config.TaskSpec;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * The board's Plan and Review modes: a review drafts a read-only `mode: review` contract a
 * person would otherwise write by hand, and a plan-only run reads as its plan, not "no results".
 */
public final class BoardModesTest implements Suite {
    @Override public String name() { return "board-modes"; }

    @Override public void run(Check check) throws Exception {
        Path project = Files.createTempDirectory("oseer-board-modes-").toRealPath();
        Path scratch = Files.createTempDirectory("oseer-board-modes-scratch-");
        Files.createDirectories(project.resolve(".oseer"));
        Files.writeString(project.resolve(".oseer/project.yaml"), """
                version: 1
                project: "modes"
                checks:
                  fast:
                    - "node --check serve.mjs"
                scopes:
                  code:
                    - "<repository>"
                defaults:
                  checks: fast
                """);

        reviewerCount(check);
        unrosteredRoleProfiles(check);
        planReviewSlots(check);
        reviewKind(check, project, scratch);
        planReady(check, project);
    }

    private static void unrosteredRoleProfiles(Check check) throws Exception {
        Path home = Files.createTempDirectory("oseer-unrostered-slots-");
        Files.createDirectories(home.resolve("profiles"));
        try (var in = BoardModesTest.class.getResourceAsStream("/dev/oseer/config/setup/policy.yaml")) {
            Files.writeString(home.resolve("policy.yaml"),
                    new String(in.readAllBytes(), StandardCharsets.UTF_8), StandardCharsets.UTF_8);
        }
        String[][] rows = {
                {"grok-review-fast", "reviewer", "x-ai", "true", "prompts/reviewer.md", "2026-12-12"},
                {"agy-review", "reviewer", "google", "true", "prompts/reviewer.md", "2026-12-12"},
                {"unverified-review", "reviewer", "openai", "true", "prompts/reviewer.md", null},
                {"writable-review", "reviewer", "anthropic", "false", "prompts/reviewer.md", "2026-12-12"}};
        for (String[] row : rows) {
            Files.writeString(home.resolve("profiles/" + row[0] + ".yaml"), "version: 1\nprofile: " + row[0]
                    + "\nrole: " + row[1] + "\nvendor: " + row[2] + "\ncommand: tool\nrunner: direct\nread_only: "
                    + row[3] + "\nargs: [\"{{prompt_file}}\"]\nprompt_template: " + row[4] + "\n"
                    + (row[5] == null ? "" : "verification:\n  verified_on: \"" + row[5] + "\"\n"),
                    StandardCharsets.UTF_8);
        }
        dev.oseer.config.UserConfig user = dev.oseer.config.UserConfig.load(home);
        List<Map<String, Object>> settings = new java.util.ArrayList<>();
        for (String[] row : rows) settings.add(Map.of("name", row[0], "vendor_id", "cli-" + row[2]));
        Map<String, Object> view = PipelineView.of(Map.of("stages", List.of(Map.of(
                "stage", "review", "kind", "role", "role", "reviewer", "would_run", "grok-review-fast",
                "candidates", List.of(Map.of("profile", "grok-review-fast", "verified", true, "eligible", true))))),
                Map.of("profiles", settings), user);
        Map<?, ?> review = ((List<?>) view.get("stages")).stream().map(Map.class::cast)
                .filter(s -> "review".equals(s.get("stage"))).findFirst().orElseThrow();
        List<String> profiles = ((List<?>) review.get("slots")).stream().map(Map.class::cast)
                .map(s -> String.valueOf(s.get("profile"))).toList();
        check.eq("roster primary stays first and verified prompted read-only extra follows",
                List.of("grok-review-fast", "agy-review"), profiles);
    }

    /**
     * The plan review is a second opinion from another vendor. A profile written only for
     * `oseer plan-review` (no prompt template) cannot run the stage: measured 2026-12-12, the
     * board put agy-plan-neon in front and the dry run refused with "has no prompt_template".
     */
    private static void planReviewSlots(Check check) throws Exception {
        Path home = Files.createTempDirectory("oseer-plan-slots-");
        Files.createDirectories(home.resolve("profiles"));
        try (var in = BoardModesTest.class.getResourceAsStream("/dev/oseer/config/setup/policy.yaml")) {
            // The shipped policy has no preparation roles; a user adds them as below.
            String policy = new String(in.readAllBytes(), StandardCharsets.UTF_8).replaceFirst("(?m)^roles:\\R",
                    "roles:\n  planner:\n    profiles: [codex-planner]\n    strategy: first\n"
                            + "  plan_reviewer:\n    profiles: [codex-plan-review]\n    strategy: first\n");
            Files.writeString(home.resolve("policy.yaml"), policy, StandardCharsets.UTF_8);
        }
        String[][] rows = {
                {"codex-planner", "planner", "openai", "prompts/planner.md"},
                {"codex-plan-review", "plan_reviewer", "openai", "prompts/plan-reviewer.md"},
                {"agy-plan-neon", "plan_reviewer", "google", null},
                {"agy-plan-review", "plan_reviewer", "google", "prompts/plan-reviewer.md"}};
        for (String[] row : rows) {
            Files.writeString(home.resolve("profiles/" + row[0] + ".yaml"), "version: 1\nprofile: " + row[0]
                    + "\nrole: " + row[1] + "\nvendor: " + row[2] + "\ncommand: tool\nrunner: direct\nread_only: true\n"
                    + "args: [\"{{prompt_file}}\"]\n" + (row[3] == null ? "" : "prompt_template: " + row[3] + "\n")
                    + "verification:\n  verified_on: \"2026-12-12\"\n", StandardCharsets.UTF_8);
        }
        dev.oseer.config.UserConfig user = dev.oseer.config.UserConfig.load(home);
        check.eq("the fixture loads", Map.of(), user.problems());
        List<Map<String, Object>> settings = new java.util.ArrayList<>();
        for (String[] row : rows) settings.add(Map.of("name", row[0], "vendor_id", "cli-" + row[2]));
        Map<String, Object> view = PipelineView.of(Map.of("stages", List.of()), Map.of("profiles", settings), user);
        Map<?, ?> review = ((List<?>) view.get("stages")).stream().map(Map.class::cast)
                .filter(s -> "plan-review".equals(s.get("stage"))).findFirst().orElse(null);
        check.that("the plan review stage is shown: " + view.get("stages") + " " + user.problems(), review != null);
        if (review == null) return;
        List<?> slots = (List<?>) review.get("slots");
        Map<?, ?> front = (Map<?, ?>) slots.get(0);
        check.eq("another vendor's prompted profile goes in front", "agy-plan-review", front.get("profile"));
        check.that("a profile with no prompt is not offered", slots.stream().map(Map.class::cast)
                .noneMatch(slot -> "agy-plan-neon".equals(slot.get("profile"))));
    }

    /** The board's "+ Reviewer" and "Remove" change one run's workflow, never the policy. */
    private static void reviewerCount(Check check) throws Exception {
        // The shipped policy has two reviewers; the built-in fallback has one, so add one first.
        dev.oseer.config.Workflow base = dev.oseer.config.Workflow.builtIn().withReviewers(2);
        List<String> names = base.stages().stream().map(dev.oseer.config.Workflow.Stage::name).toList();
        check.that("two reviewers are review and review-second", names.contains("review") && names.contains("review-second"));
        List<String> one = base.withReviewers(1).stages().stream().map(dev.oseer.config.Workflow.Stage::name).toList();
        check.that("one reviewer drops the second", one.contains("review") && !one.contains("review-second"));
        check.eq("and keeps every other stage", names.size() - 1, one.size());
        var three = base.withReviewers(3);
        List<String> threeNames = three.stages().stream().map(dev.oseer.config.Workflow.Stage::name).toList();
        check.eq("a third reviewer comes right after the second",
                threeNames.indexOf("review-second") + 1, threeNames.indexOf("review-third"));
        check.eq("and is a reviewer", 3, three.stagesFor("reviewer").size());
        check.that("out of range changes nothing", base.withReviewers(7) == base && base.withReviewers(0) == base);
        check.eq("the count the board sends", List.of("--reviewers", "3"), LaunchCommandBuilder.reviewers(Map.of("reviewers", 3)));
        check.eq("no count, no flag", List.of(), LaunchCommandBuilder.reviewers(Map.of()));
        try {
            LaunchCommandBuilder.reviewers(Map.of("reviewers", 0));
            check.that("zero reviewers is refused", false);
        } catch (RunLauncher.Refused refused) {
            check.eq("zero reviewers is refused", "reviewers_invalid", refused.code());
        }
        check.eq("a continuation reads the count its run used", 1, dev.oseer.config.UserConfig.reviewersIn(
                List.of(Map.of("stage", "implement", "run", "role", "role", "implementer"),
                        Map.of("stage", "review", "run", "role", "role", "reviewer"))));
    }

    private static void reviewKind(Check check, Path project, Path scratch) throws Exception {
        var built = LaunchCommandBuilder.buildPreview("review", Map.of(
                        "base_ref", "main", "prior_writers", List.of("google", "Google"),
                        "goal", "  error   handling\n in uploads ", "in_place", true),
                project, "run-abc123", scratch, task -> false, null);
        check.eq("a review runs a drafted contract", "run", built.argv().get(0));
        check.that("the contract lives with the project's tasks",
                built.argv().get(1).replace('\\', '/').endsWith(".oseer/tasks/review-abc123.yaml"));
        check.that("work in place is passed through", built.argv().contains("--in-place"));
        check.that("the run id is the previewed one", built.argv().contains("run-abc123"));
        check.that("no planner is admitted for a review", !built.argv().contains("--prepare"));
        check.eq("the label names the base and the authors", "review · main · by google", built.label());
        String yaml = built.taskText();
        check.contains("the contract is read-only review", yaml, "mode: review");
        check.contains("authors are deduplicated and lowercased", yaml, "prior_writers: [google]\n");
        check.contains("the base is recorded", yaml, "base_ref: main");
        check.contains("the only scope is used", yaml, "scope: code");
        check.contains("the focus is kept and says nothing changes", yaml, "do not change the code");
        check.contains("whitespace in the focus collapses", yaml, "error handling in uploads (review only");
        TaskSpec spec = TaskSpec.parse(yaml, "review-abc123.yaml");
        check.eq("the drafted contract parses as a review", "review", spec.mode());
        check.eq("and keeps its authors", List.of("google"), spec.priorWriters());

        var processes = new dev.oseer.process.ProcessRunner();
        for (List<String> step : List.of(List.of("git", "init", "-q", "-b", "main"),
                List.of("git", "-c", "user.email=t@example.invalid", "-c", "user.name=t", "commit", "-q",
                        "--allow-empty", "-m", "base"))) {
            processes.run(step, project, java.time.Duration.ofSeconds(30));
        }
        var unnamed = LaunchCommandBuilder.buildPreview("review", Map.of("base_ref", "main"),
                project, "run-anon01", scratch, task -> false, null);
        check.contains("with no authors named, a branch nobody signed is a person's", unnamed.taskText(),
                "prior_writers: [human]");
        check.contains("and the label says the authors were found, not named", unnamed.label(), "detected");
        Files.writeString(project.resolve("wrote.txt"), "written by a run\n");
        var git = new dev.oseer.git.GitRepository(project, processes);
        String mergeBase = git.mergeBase("main");
        String candidate = git.sourceFingerprint(mergeBase);
        Path runs = project.resolve(".oseer/runs/run-wrote001");
        Files.createDirectories(runs);
        Files.writeString(runs.resolve("task-run.json"), "{\"writer_vendors\":[\"google\",\"qwen\"],"
                + "\"diff_base_commit\":\"" + mergeBase + "\",\"candidate_fingerprint\":\"" + candidate + "\"}");
        Path broken = project.resolve(".oseer/runs/run-broken01");
        Files.createDirectories(broken);
        Files.writeString(broken.resolve("task-run.json"), "{not json");
        Path elsewhere = project.resolve(".oseer/runs/run-other01");
        Files.createDirectories(elsewhere);
        Files.writeString(elsewhere.resolve("task-run.json"), "{\"writer_vendors\":[\"openai\"],"
                + "\"diff_base_commit\":\"0000000000000000000000000000000000000000\"}");
        var found = LaunchCommandBuilder.buildPreview("review", Map.of("base_ref", "main"),
                project, "run-anon02", scratch, task -> false, null);
        check.contains("an Overseer run's writers are found as their developers", found.taskText(),
                "prior_writers: [google, qwen]");
        check.contains("and named as evidence", found.label(), "run-wrote001");
        check.that("a run from another base is not this branch's author", !found.taskText().contains("openai"));
        Files.writeString(project.resolve("wrote.txt"), "and then edited by someone\n");
        refused(check, "a tree that moved since the recorded run asks for its authors", "authors_unknown",
                Map.of("base_ref", "main"), project, scratch);
        Files.writeString(project.resolve("wrote.txt"), "written by a run\n");
        check.eq("agents' commit trailers map to authors", "claude", ReviewAuthors.author(" Claude Opus 5.5 <noreply@anthropic.com>"));
        check.eq("Codex signs as codex", "codex", ReviewAuthors.author("Codex <codex@openai.com>"));
        // PR #70 review m4: a git log that fails says nothing about who wrote the branch.
        ReviewAuthors.Found unreadable = ReviewAuthors.detect(project, "no-such-base-ref");
        check.that("a failed git log leaves the author unknown, not human: " + unreadable,
                !unreadable.unknown().isEmpty() && !unreadable.authors().contains("human"));
        refused(check, "an unknown author is refused", "authors_invalid",
                Map.of("base_ref", "main", "prior_writers", List.of("somebody")), project, scratch);
        refused(check, "an option-shaped base is refused", "base_invalid",
                Map.of("base_ref", "--output=x", "prior_writers", List.of("human")), project, scratch);
        refused(check, "a missing base is refused", "base_invalid",
                Map.of("prior_writers", List.of("human")), project, scratch);

        Path several = Files.createTempDirectory("oseer-board-modes-several-").toRealPath();
        Files.createDirectories(several.resolve(".oseer"));
        Files.writeString(several.resolve(".oseer/project.yaml"), """
                version: 1
                project: "several"
                checks:
                  fast:
                    - "true"
                scopes:
                  api:
                    - "api"
                  web:
                    - "web"
                defaults:
                  checks: fast
                """);
        refused(check, "several scopes need a choice", "scope_required",
                Map.of("base_ref", "main", "prior_writers", List.of("human")), several, scratch);
        var scoped = LaunchCommandBuilder.buildPreview("review", Map.of("base_ref", "main",
                "prior_writers", List.of("human"), "scope", "web"), several, "run-s1", scratch, task -> false, null);
        check.contains("a chosen scope is used", scoped.taskText(), "scope: web");
        check.contains("an empty focus reviews the branch", scoped.taskText(), "Review the changes on this branch against main");
    }

    private static void refused(Check check, String label, String code, Map<String, Object> params,
                                Path project, Path scratch) {
        try {
            LaunchCommandBuilder.buildPreview("review", params, project, "run-x", scratch, task -> false, null);
            check.that(label, false);
        } catch (RunLauncher.Refused refusal) {
            check.eq(label, code, refusal.code());
        }
    }

    private static void planReady(Check check, Path project) throws Exception {
        String runId = "run-plan0001";
        Path run = project.resolve(".oseer/runs").resolve(runId);
        Files.createDirectories(run);
        Files.writeString(run.resolve("run.json"), """
                {"run_id":"run-plan0001","task_id":"add-health","reserved_at":"2026-12-11T10:00:00Z","prepared":true}
                """, StandardCharsets.UTF_8);
        for (String[] role : new String[][] {{"planner", "prepare"}, {"plan_reviewer", "plan-review"}}) {
            Files.writeString(run.resolve("view-" + role[0] + ".json"), """
                    {"run_id":"run-plan0001","role":"%s","stage":"%s","profile":"p","vendor":"v",
                     "view_state":"completed","code":"ok","duration_millis":1000}
                    """.formatted(role[0], role[1]), StandardCharsets.UTF_8);
        }
        Files.createDirectories(project.resolve(".oseer/tasks"));
        Files.writeString(project.resolve(".oseer/tasks/add-health.yaml"), """
                version: 1
                id: add-health
                goal: "Add a health endpoint"
                non_goals:
                  - "No UI changes"
                risk: medium
                scope: code
                checks: fast
                subtasks:
                  - id: route
                    goal: "Add the route"
                  - id: test
                    goal: "Add a smoke test"
                    depends_on: [route]
                """, StandardCharsets.UTF_8);

        Map<String, Object> timeline = RunTimeline.read(project, runId);
        check.eq("a prepared run with no workflow steps is a plan", "plan_ready", timeline.get("state"));
        check.eq("and succeeded", true, timeline.get("ok"));
        Map<?, ?> plan = (Map<?, ?>) timeline.get("plan");
        check.eq("the plan names its task", "add-health", plan.get("task_id"));
        check.eq("the plan carries the goal", "Add a health endpoint", plan.get("goal"));
        check.eq("subtasks keep their order", 2, ((List<?>) plan.get("subtasks")).size());
        check.eq("the scope is plain text", "code", plan.get("scope"));
        check.eq("the plan says where to build it", project.toString(), plan.get("project"));
        check.that("the timeline serialises", dev.oseer.json.Json.write(timeline).contains("\"plan_ready\""));
        check.eq("the run list agrees", "plan_ready", stateInList(project, runId));

        Files.createDirectories(project.resolve(".oseer/runs").resolve(runId + "--implementer-0"));
        check.that("a run that reached the workflow is not a plan",
                !"plan_ready".equals(RunTimeline.read(project, runId).get("state")));
        check.that("and the run list agrees", !"plan_ready".equals(stateInList(project, runId)));

        check.eq("a run found in the project resolves to the project", project, Dashboard.runRoot(project, runId));
        check.eq("an unknown run falls back to the project", project, Dashboard.runRoot(project, "run-missing01"));
    }

    private static Object stateInList(Path project, String runId) throws Exception {
        Map<String, Object> state = Dashboard.snapshot(project,
                dev.oseer.config.UserConfig.load(project.resolve("empty-home")));
        for (Object row : (List<?>) state.get("runs")) {
            if (row instanceof Map<?, ?> map && runId.equals(map.get("run_id"))) return map.get("state");
        }
        return null;
    }
}
