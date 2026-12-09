package dev.oseer.dashboard;

import dev.oseer.config.RunOverride;
import dev.oseer.config.UserConfig;
import dev.oseer.config.UserSetup;
import dev.oseer.run.CastPreview;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Phase 1: a board choice is launched exactly, or the preview says why not. */
public final class ModelDriftTest implements Suite {
    public String name() { return "model-drift"; }

    @SuppressWarnings("unchecked")
    public void run(Check check) throws Exception {
        Path home = Files.createTempDirectory("oseer-model-drift-");
        new UserSetup().run(home);
        UserConfig user = UserConfig.load(home);
        check.that("setup writes a Claude Code implementer starter", Files.isRegularFile(home.resolve("profiles/claude-implement.yaml")));
        check.eq("the Claude review starter carries a model", "opus", user.profiles().get("claude-review").model());
        check.that("and passes it per call", user.profiles().get("claude-review").args().contains("{{model}}"));
        check.eq("the Claude implementer starter is Claude Code, not Antigravity", "claude",
                user.profiles().get("claude-implement").command());

        RunOverride overlay = RunOverride.fromArgs(new String[] {
                "--use", "review=claude-review", "--model", "review=sonnet",
                "--use", "implement=codex-implement", "--model", "implement=gpt-9"});
        List<Map<String, Object>> cast = CastPreview.of(user, overlay);
        Map<String, Object> review = cast.stream().filter(r -> "review".equals(r.get("stage"))).findFirst().orElseThrow();
        check.eq("the cast shows the run's model, not the profile's", "sonnet", review.get("model"));
        check.eq("from this run's overlay", true, review.get("from_overlay"));
        Map<String, Object> implement = cast.stream().filter(r -> "implement".equals(r.get("stage"))).findFirst().orElseThrow();
        check.eq("a profile without {{model}} is refused in the cast", "run_override_undeliverable", implement.get("refused"));

        Map<String, Object> params = Map.of(
                "use", Map.of("review", "claude-review", "implement", "codex-implement"),
                "model", Map.of("review", "sonnet", "implement", "gpt-9", "ghost", "x"));
        ModelDrift.Result result = ModelDrift.check(params, Map.of("cast", cast));
        check.that("drift refuses the preview", result.refused());
        check.eq("exactly the undeliverable stage drifts", List.of("implement"),
                result.drift().stream().map(d -> d.get("stage")).toList());
        check.contains("the reason is the profile's", ModelDrift.describe(result.drift()), "{{model}}");
        check.eq("a stage the dry run does not show is unverified, not drift", List.of("ghost"), result.unverified());

        ModelDrift.Result clean = ModelDrift.check(Map.of("model", Map.of("review", "sonnet")),
                Map.of("summary", Map.of("cast", cast)));
        check.that("a matching cast (from a run summary) passes", !clean.refused());
        ModelDrift.Result moved = ModelDrift.check(Map.of("use", Map.of("review", "grok-review"), "model", Map.of("review", "sonnet")),
                Map.of("cast", cast));
        check.that("a stage whose profile moved drifts even on the same model", moved.refused());
        check.that("no models chosen, nothing to check", !ModelDrift.check(Map.of(), Map.of()).refused());
    }
}
