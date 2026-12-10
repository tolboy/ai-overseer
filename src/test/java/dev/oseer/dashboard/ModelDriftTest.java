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
        check.eq("an unverified pin stays unresolved", "profile_unverified", review.get("unresolved"));
        check.that("and is not refused just for being unverified", review.get("refused") == null);
        Map<String, Object> implement = cast.stream().filter(r -> "implement".equals(r.get("stage"))).findFirst().orElseThrow();
        check.eq("a profile without {{model}} is refused in the cast", "run_override_undeliverable", implement.get("refused"));

        Map<String, Object> params = Map.of(
                "use", Map.of("review", "claude-review", "implement", "codex-implement"),
                "model", Map.of("review", "sonnet", "implement", "gpt-9", "ghost", "x"));
        ModelDrift.Result result = ModelDrift.check(params, Map.of("cast", cast));
        check.that("drift refuses the preview", result.refused());
        check.eq("the undeliverable stage and a missing stage both drift", List.of("implement", "ghost"),
                result.drift().stream().map(d -> d.get("stage")).toList());
        check.contains("the reason is the profile's", ModelDrift.describe(result.drift()), "{{model}}");
        check.contains("a missing stage says the cast has no row", ModelDrift.describe(result.drift()),
                "no cast row");
        check.eq("nothing here is unverified", List.of(), result.unverified());

        ModelDrift.Result clean = ModelDrift.check(Map.of("model", Map.of("review", "sonnet")),
                Map.of("summary", Map.of("cast", List.of(review))));
        check.that("a matching cast (from a run summary) passes", !clean.refused());
        ModelDrift.Result refusedRow = ModelDrift.check(Map.of("model", Map.of("review", "sonnet")),
                Map.of("cast", cast));
        check.that("a refused cast row drifts even when the selected stage matches", refusedRow.refused());
        check.that("and names that stage", refusedRow.drift().stream().anyMatch(d -> "implement".equals(d.get("stage"))));
        ModelDrift.Result moved = ModelDrift.check(Map.of("use", Map.of("review", "grok-review"), "model", Map.of("review", "sonnet")),
                Map.of("cast", List.of(review)));
        check.that("a stage whose profile moved drifts even on the same model", moved.refused());
        ModelDrift.Result pinOnly = ModelDrift.check(Map.of("use", Map.of("review", "grok-review")),
                Map.of("cast", List.of(review)));
        check.that("a profile pin that moved drifts with no model override", pinOnly.refused());
        ModelDrift.Result effortOnly = ModelDrift.check(Map.of("effort", Map.of("review", "high")),
                Map.of("cast", List.of(review)));
        check.that("a requested effort the cast dropped is drift", effortOnly.refused());
        ModelDrift.Result prepare = ModelDrift.check(Map.of(
                        "use", Map.of("prepare", "claude-plan"),
                        "model", Map.of("plan", "opus", "ghost", "x")),
                Map.of("cast", List.of(review)));
        check.that("a missing prepare row is drift",
                prepare.drift().stream().anyMatch(d -> "prepare".equals(d.get("stage"))));
        check.that("a missing plan row is drift",
                prepare.drift().stream().anyMatch(d -> "plan".equals(d.get("stage"))));
        check.that("and a missing selected stage is still drift",
                prepare.drift().stream().anyMatch(d -> "ghost".equals(d.get("stage"))));
        check.that("no models chosen, nothing to check", !ModelDrift.check(Map.of(), Map.of()).refused());

        ModelDrift.Result planReview = ModelDrift.check(Map.of(
                        "use", Map.of("plan-review", "claude-plan"),
                        "model", Map.of("plan-review", "opus")),
                Map.of("cast", List.of(review)));
        check.that("a missing plan-review row is drift",
                planReview.drift().stream().anyMatch(row -> "plan-review".equals(row.get("stage"))));
        ModelDrift.Result preparedRow = ModelDrift.check(
                Map.of("use", Map.of("prepare", "claude-plan"), "model", Map.of("prepare", "opus")),
                Map.of("cast", List.of(Map.of("stage", "prepare", "profile", "claude-plan", "model", "opus"))));
        check.that("a prepare cast row that matches is not drift", !preparedRow.refused());
        ModelDrift.Result reused = ModelDrift.check(Map.of("model", Map.of("prepare", "opus")),
                Map.of("skipped_stages", List.of(Map.of("stage", "prepare", "reason", "contract_reused"))));
        check.that("a reused contract skips prepare instead of drifting", !reused.refused());
        check.eq("and names the skipped stage", List.of("prepare"), reused.skipped());

        ModelDrift.Result skippedStage = ModelDrift.check(Map.of(
                        "use", Map.of("review", "claude-review"),
                        "model", Map.of("review", "sonnet")),
                Map.of("cast", List.of(review),
                        "skipped_stages", List.of(Map.of("stage", "review", "reason", "condition_not_met"))));
        check.that("a selected stage the workflow will skip is not drift", !skippedStage.refused());
        check.eq("and it is reported in the skipped list", List.of("review"), skippedStage.skipped());
        ModelDrift.Result skippedRow = ModelDrift.check(Map.of("model", Map.of("review", "sonnet")),
                Map.of("cast", List.of(Map.of("stage", "review", "profile", "other", "model", "haiku",
                        "skipped", true))));
        check.that("a cast row marked skipped is not drift even when the model differs", !skippedRow.refused());
        check.eq("the skipped row is listed", List.of("review"), skippedRow.skipped());

        RunOverride wrongRole = RunOverride.fromArgs(new String[] {"--use", "review=claude-implement"});
        List<Map<String, Object>> draft = CastPreview.of(user, wrongRole, "high", Boolean.FALSE, Boolean.FALSE);
        Map<String, Object> wrong = draft.stream().filter(row -> "review".equals(row.get("stage")))
                .findFirst().orElseThrow();
        check.eq("a pin for the wrong role is refused", "role_mismatch", wrong.get("refused"));
        check.eq("and the cast row is unresolved", "role_mismatch", wrong.get("unresolved"));
        Map<String, Object> inactive = draft.stream().filter(row -> "look".equals(row.get("stage")))
                .findFirst().orElseThrow();
        check.eq("a stage the draft already skips is not a refusal", true, inactive.get("skipped"));
        check.eq("and names the condition the draft decided", "condition_not_met:visual_qa_required",
                inactive.get("reason"));

        // M3: new-goal Preview pinRejection also refuses vision_capability_unverified,
        // connection_unavailable, and role_effort_unsupported, keeping model/effort visible.
        Files.createDirectories(home.resolve("connections"));
        Files.writeString(home.resolve("connections/disabled-conn.yaml"), """
                version: 1
                connection: disabled-conn
                provider: openrouter
                protocol: openai_chat
                base_url: 'https://openrouter.ai/api/v1'
                auth:
                  type: api_key
                  credential_ref: env:DISABLED_TEST_KEY
                enabled: false
                """);
        Files.writeString(home.resolve("connections/enabled-conn.yaml"), """
                version: 1
                connection: enabled-conn
                provider: openrouter
                protocol: openai_chat
                base_url: 'https://openrouter.ai/api/v1'
                auth:
                  type: api_key
                  credential_ref: env:ENABLED_TEST_KEY
                enabled: true
                """);
        Files.writeString(home.resolve("profiles/vqa-no-vision.yaml"), """
                version: 1
                profile: vqa-no-vision
                role: visual_qa
                vendor: anthropic
                model: claude-opus-4-6
                command: claude
                args: ["--model", "{{model}}"]
                read_only: true
                capabilities:
                  vision:
                    delivery: workspace_file
                    verification: required
                prompt_template: prompts/visual-qa.md
                json_schema: schemas/visual-qa.json
                verification:
                  probe: "describe a known image"
                """);
        Files.writeString(home.resolve("profiles/api-disabled-rev.yaml"), """
                version: 1
                profile: api-disabled-rev
                role: reviewer
                runner: api
                connection: disabled-conn
                model_vendor: anthropic
                model: claude-sonnet-4-6
                read_only: true
                prompt_template: prompts/reviewer.md
                json_schema: schemas/reviewer.json
                enforce_schema: true
                limits:
                  wall_clock_minutes: 5
                  max_output_tokens: 2048
                verification:
                  verified_on: "2026-10-29"
                """);
        Files.writeString(home.resolve("profiles/bad-effort-rev.yaml"), """
                version: 1
                profile: bad-effort-rev
                role: reviewer
                runner: api
                connection: enabled-conn
                model_vendor: anthropic
                model: claude-sonnet-4-6
                effort: high
                read_only: true
                prompt_template: prompts/reviewer.md
                json_schema: schemas/reviewer.json
                enforce_schema: true
                limits:
                  wall_clock_minutes: 5
                  max_output_tokens: 2048
                verification:
                  verified_on: "2026-10-29"
                """);
        Files.writeString(home.resolve("policy.yaml"), """
                version: 1
                roles:
                  implementer: { profiles: [codex-implement], strategy: first, require_independent_vendor: false }
                  reviewer: { profiles: [claude-review], strategy: first, require_independent_vendor: true }
                  visual_qa: { profiles: [vqa-no-vision], strategy: first, require_independent_vendor: true }
                review:
                  required_for_risk: [medium, high]
                """);
        UserConfig pinUser = UserConfig.load(home);

        RunOverride vqaPin = RunOverride.fromArgs(new String[] {"--use", "look=vqa-no-vision"});
        List<Map<String, Object>> vqaCast = CastPreview.of(pinUser, vqaPin, "high", Boolean.FALSE, Boolean.TRUE);
        Map<String, Object> vqaRow = vqaCast.stream().filter(r -> "look".equals(r.get("stage"))).findFirst().orElseThrow();
        check.eq("visual_qa pin without verified vision is unresolved", "vision_capability_unverified",
                vqaRow.get("unresolved"));
        check.eq("visual_qa pin still shows its model", "claude-opus-4-6", vqaRow.get("model"));

        RunOverride connPin = RunOverride.fromArgs(new String[] {"--use", "review=api-disabled-rev"});
        List<Map<String, Object>> connCast = CastPreview.of(pinUser, connPin, "high", Boolean.FALSE, Boolean.FALSE);
        Map<String, Object> connRow = connCast.stream().filter(r -> "review".equals(r.get("stage"))).findFirst().orElseThrow();
        check.eq("disabled connection pin is unresolved", "connection_unavailable", connRow.get("unresolved"));
        check.eq("disabled connection pin still shows its model", "claude-sonnet-4-6", connRow.get("model"));

        RunOverride effortPin = RunOverride.fromArgs(new String[] {"--use", "review=bad-effort-rev"});
        List<Map<String, Object>> effortCast = CastPreview.of(pinUser, effortPin, "high", Boolean.FALSE, Boolean.FALSE);
        Map<String, Object> effortRow = effortCast.stream().filter(r -> "review".equals(r.get("stage"))).findFirst().orElseThrow();
        check.eq("unsupported saved effort pin is unresolved", "role_effort_unsupported", effortRow.get("unresolved"));
        check.eq("unsupported effort pin still shows its effort", "high", effortRow.get("effort"));
        check.that("the skip wins over the wrong-role pin", inactive.get("refused") == null);

        List<Map<String, Object>> quick = CastPreview.of(user, RunOverride.NONE, "low", Boolean.FALSE, Boolean.FALSE);
        Map<String, Object> skippedReview = quick.stream().filter(row -> "review".equals(row.get("stage")))
                .findFirst().orElseThrow();
        check.eq("an explicit non-review mode skips review when the risk does not require it",
                true, skippedReview.get("skipped"));
        check.eq("and names review_required", "condition_not_met:review_required", skippedReview.get("reason"));
    }
}
