package dev.oseer.dashboard;

import dev.oseer.config.Policy;
import dev.oseer.config.ProjectConfig;
import dev.oseer.config.TaskSpec;
import dev.oseer.config.UserConfig;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * L8: the Overview cast showed a LOOK card for the visual role on a task with
 * {@code visual_qa.required: false}, whose look stages the run then skipped.
 */
public final class OverviewCastTest implements Suite {
    @Override public String name() { return "overview-cast"; }

    @Override public void run(Check check) throws Exception {
        Policy policy = Policy.parse("""
                version: 1
                roles:
                  implementer:
                    profiles: [writer]
                  reviewer:
                    profiles: [reader]
                  visual_qa:
                    profiles: [eyes]
                """, "policy.yaml");
        UserConfig user = new UserConfig(Path.of("home"), policy, Map.of(), Map.of(), true);
        ProjectConfig project = ProjectConfig.parse("""
                version: 1
                project: fresh
                checks:
                  fast: []
                scopes:
                  code: ["<repository>"]
                """, "project.yaml");
        String base = """
                version: 1
                id: s1-01
                goal: Record the environment
                risk: medium
                scope: code
                checks: fast
                acceptance: ["echo ok"]
                """;
        TaskSpec.ResolvedTask noLook = TaskSpec.parse(base + """
                visual_qa:
                  required: false
                """, "task.yaml").resolve(project, "task.yaml");

        List<Map<String, Object>> whole = DashboardState.rosterPlan(user, null);
        check.that("with no task the cast is the whole roster, as before",
                whole.stream().anyMatch(row -> "visual_qa".equals(row.get("role")) && row.get("skipped") == null));

        List<Map<String, Object>> cast = DashboardState.rosterPlan(user,
                new DashboardState.CastTask("s1-01", noLook));
        Map<String, Object> look = cast.stream().filter(row -> "visual_qa".equals(row.get("role")))
                .findFirst().orElseThrow();
        check.eq("a task without visual QA marks the look stage skipped",
                "condition_not_met:visual_qa_required", look.get("skipped"));
        check.eq("and names the task it was judged for", "s1-01", look.get("skipped_for"));
        Map<String, Object> writer = cast.stream().filter(row -> "implementer".equals(row.get("role")))
                .findFirst().orElseThrow();
        check.eq("the implementer is not skipped", null, writer.get("skipped"));

        // Review finding R13: a run file's task_id is not a path the dashboard follows.
        Path root = Files.createTempDirectory("oseer-cast");
        Files.createDirectories(root.resolve(".oseer/tasks"));
        Files.writeString(root.resolve(".oseer/tasks/s1-01.yaml"), base);
        Path outside = Files.createTempDirectory("oseer-cast-outside").resolve("secret.yaml");
        Files.writeString(outside, base);
        check.eq("a plain task id resolves under .oseer/tasks",
                root.resolve(".oseer/tasks/s1-01.yaml"), DashboardState.taskFileFor(root, "s1-01"));
        check.eq("an absolute path is refused", null,
                DashboardState.taskFileFor(root, outside.toString()));
        check.eq("a relative climb is refused", null,
                DashboardState.taskFileFor(root, "../../" + outside.getFileName()));
        try {
            Files.createSymbolicLink(root.resolve(".oseer/tasks/linked.yaml"), outside);
            check.eq("a task file linking out of .oseer/tasks is refused", null,
                    DashboardState.taskFileFor(root, "linked"));
        } catch (UnsupportedOperationException | java.io.IOException noLinks) {
            // Windows without the symlink privilege: the containment check is unchanged.
        }
        check.eq("castTask does not read a task outside the project", null,
                DashboardState.castTask(root, List.of(Map.of("task_id", outside.toString())), List.of()));
    }
}
