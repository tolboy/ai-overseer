package dev.oseer;

import dev.oseer.cli.ContinuationClaim;
import dev.oseer.config.Profile;
import dev.oseer.config.RunOverride;
import dev.oseer.config.TaskSpec;
import dev.oseer.config.Workflow;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.util.List;
import java.util.Map;

/**
 * Per-run overlays must not rewrite ~/.oseer, and a Unity task must be able to require
 * visual QA without inventing a browser scenario.
 */
public final class RunOverrideTest implements Suite {

    @Override public String name() { return "run-override"; }

    @Override public void run(Check check) {
        fromArgs(check);
        taskYaml(check);
        cliWinsOverTask(check);
        hostOverlayFindsTheDeclaredTwin(check);
        effortMustReachTheVendor(check);
        modelIsForThisRunOnlyAndMustReach(check);
        survivesTheProcessHop(check);
        agentEvidenceNeedsNoBrowserScenario(check);
        agentEvidenceRewritesTheChain(check);
        bumpRunIds(check);
    }

    private void fromArgs(Check check) {
        RunOverride overlay = RunOverride.fromArgs(new String[] {
                "run", "level-bakery",
                "--use", "review-second=claude-review",
                "--effort", "review-second=xhigh",
                "--host", "review-second=orca"
        });
        check.eq("pin", "claude-review", overlay.toMap().get("profile") instanceof Map<?, ?> map
                ? map.get("review-second") : null);
        check.eq("effort", "xhigh", overlay.toMap().get("effort") instanceof Map<?, ?> map
                ? map.get("review-second") : null);
        check.eq("host", "orca", overlay.toMap().get("host") instanceof Map<?, ?> map
                ? map.get("review-second") : null);
        check.rejects("host is only orca", "only overlay runner is orca",
                () -> RunOverride.fromArgs(new String[] {"--host", "look=direct"}));
        check.rejects("malformed pair", "stage=value",
                () -> RunOverride.fromArgs(new String[] {"--use", "review-second"}));
        check.that("absent flags are empty", RunOverride.fromArgs(new String[] {"run", "t"}).isEmpty());
    }

    private void taskYaml(Check check) {
        TaskSpec spec = TaskSpec.parse("""
                version: 1
                id: bakery
                goal: add a level
                risk: medium
                scope: [Assets]
                checks: [compile]
                use:
                  review-second:
                    profile: claude-review
                    effort: xhigh
                    host: orca
                  look:
                    profile: claude-visual-qa-mcp
                """, "task.yaml");
        Map<String, Object> use = spec.use().toMap();
        check.eq("task pin", "claude-review", nested(use, "profile", "review-second"));
        check.eq("task host", "orca", nested(use, "host", "review-second"));
        check.eq("look pin", "claude-visual-qa-mcp", nested(use, "profile", "look"));
        check.rejects("unknown use key", "unsupported key",
                () -> TaskSpec.parse("""
                        version: 1
                        id: bakery
                        goal: add a level
                        risk: medium
                        scope: [Assets]
                        checks: [compile]
                        use:
                          review-second:
                            colour: red
                        """, "task.yaml"));
    }

    private void cliWinsOverTask(Check check) {
        RunOverride task = RunOverride.fromArgs(new String[] {
                "--effort", "review-second=max", "--host", "review-second=orca"});
        RunOverride cli = RunOverride.fromArgs(new String[] {
                "--effort", "review-second=xhigh"});
        RunOverride merged = task.merged(cli);
        check.eq("later overlay wins", "xhigh", nested(merged.toMap(), "effort", "review-second"));
        check.eq("untouched keys remain", "orca", nested(merged.toMap(), "host", "review-second"));
    }

    /**
     * The host overlay moves a stage to a profile the operator declared for Orca. It does
     * not turn a grant-carrying direct profile into one, because worker-start forwards
     * agent, model and effort and nothing else.
     */
    private void hostOverlayFindsTheDeclaredTwin(Check check) {
        Profile direct = Profile.parse("""
                version: 1
                profile: claude-review
                role: reviewer
                vendor: claude
                model: opus
                effort: max
                command: claude
                runner: direct
                read_only: true
                args: ["-p", "--effort", "{{effort}}", "--allowedTools", "Read,Grep"]
                verification:
                  verified_on: "2026-09-01"
                """, "claude-review.yaml");
        Profile twin = Profile.parse("""
                version: 1
                profile: orca-claude-review
                role: reviewer
                vendor: claude
                model: opus
                effort: max
                command: claude
                runner: orca
                prompt_delivery: workspace_file
                read_only: true
                verification:
                  verified_on: "2026-09-01"
                """, "orca-claude-review.yaml");
        RunOverride host = RunOverride.fromArgs(new String[] {"--host", "review-second=orca"});
        Map<String, Profile> roster = Map.of(direct.name(), direct, twin.name(), twin);

        check.eq("the declared twin runs the stage", "orca-claude-review",
                host.adapt("review-second", direct, roster).name());
        check.eq("nothing to refuse", null, host.problem("review-second", direct, roster));
        check.eq("the home profile is untouched", "direct", direct.runner());

        Map<String, Profile> alone = Map.of(direct.name(), direct);
        check.eq("without a twin the grants are not silently dropped", "claude-review",
                host.adapt("review-second", direct, alone).name());
        String refusal = host.problem("review-second", direct, alone);
        check.that("and the refusal names what would be lost",
                refusal != null && refusal.contains("tool grants") && refusal.contains("runner: orca"));

        Profile unstamped = Profile.parse("""
                version: 1
                profile: orca-claude-review
                role: reviewer
                vendor: claude
                model: opus
                command: claude
                runner: orca
                prompt_delivery: workspace_file
                read_only: true
                """, "orca-claude-review.yaml");
        String unverified = host.problem("review-second", direct,
                Map.of(direct.name(), direct, unstamped.name(), unstamped));
        check.that("a prepared but unstamped twin is told to be stamped, not written again",
                unverified != null && unverified.contains("--verify orca-claude-review"));
        // `profiles --verify` refuses a profile with no probe, so that advice alone led into a
        // refusal. A twin without one is told which probe line to add first.
        check.contains("a twin with no probe is given the Orca channel probe to add",
                unverified, "oseer probe orca --agent claude");
        Profile probed = Profile.parse("""
                version: 1
                profile: orca-claude-review
                role: reviewer
                vendor: claude
                model: opus
                command: claude
                runner: orca
                prompt_delivery: workspace_file
                read_only: true
                verification:
                  probe: "oseer probe orca --agent claude --model {{model}} --worktree {{worktree}}"
                  expect: "probe-answer: matched"
                """, "orca-claude-review.yaml");
        String toStamp = host.problem("review-second", direct,
                Map.of(direct.name(), direct, probed.name(), probed));
        check.that("a twin that has its probe is only told to run it",
                toStamp != null && toStamp.contains("--verify orca-claude-review --confirm")
                        && !toStamp.contains("no verification.probe"));

        Profile bare = Profile.parse("""
                version: 1
                profile: bare-review
                role: reviewer
                vendor: claude
                model: opus
                command: claude
                runner: direct
                read_only: true
                verification:
                  verified_on: "2026-09-01"
                """, "bare-review.yaml");
        Profile hosted = host.adapt("review-second", bare, Map.of(bare.name(), bare));
        check.eq("a direct stamp cannot verify another transport", "direct", hosted.runner());
        check.that("bare profile needs an explicitly verified twin",
                host.problem("review-second", bare, Map.of()) != null);
        check.eq("a dispatch without a stage name is not an overlay miss",
                "direct", RunOverride.NONE.adapt(null, direct, roster).runner());
    }

    /**
     * An effort Overseer cannot deliver is worse than none: the evidence would claim it. The
     * overlay is held to exactly the rules {@code Profile.parse} applies to a file.
     */
    private void effortMustReachTheVendor(Check check) {
        Profile carries = Profile.parse("""
                version: 1
                profile: claude-review
                role: reviewer
                vendor: claude
                model: opus
                effort: max
                command: claude
                runner: direct
                read_only: true
                args: ["-p", "--effort", "{{effort}}"]
                verification:
                  verified_on: "2026-09-01"
                """, "claude-review.yaml");
        Profile silent = Profile.parse("""
                version: 1
                profile: codex-review
                role: reviewer
                vendor: openai
                model: gpt-5
                command: codex
                runner: direct
                read_only: true
                args: ["exec", "--model", "{{model}}"]
                verification:
                  verified_on: "2026-09-01"
                """, "codex-review.yaml");
        RunOverride overlay = RunOverride.fromArgs(new String[] {"--effort", "review=xhigh"});

        check.eq("a profile that forwards it gets it", "xhigh",
                overlay.adapt("review", carries, Map.of()).effort());
        check.eq("and is not refused", null, overlay.problem("review", carries, Map.of()));

        check.eq("a profile that cannot forward it is left alone", null,
                overlay.adapt("review", silent, Map.of()).effort());
        String refusal = overlay.problem("review", silent, Map.of());
        check.that("and the run is stopped with the reason",
                refusal != null && refusal.contains("{{effort}}"));
    }

    /**
     * The pipeline board sends a model per stage. It applies to this run only (the profile on
     * disk is untouched), and a profile that cannot pass {{model}} to its CLI is refused
     * rather than silently running the CLI default.
     */
    private void modelIsForThisRunOnlyAndMustReach(Check check) {
        Profile carries = Profile.parse("""
                version: 1
                profile: claude-review
                role: reviewer
                vendor: claude
                model: opus
                command: claude
                runner: direct
                read_only: true
                effort: max
                args: ["-p", "--model", "{{model}}", "--effort", "{{effort}}"]
                verification:
                  verified_on: "2026-09-01"
                """, "claude-review.yaml");
        Profile silent = Profile.parse("""
                version: 1
                profile: claude-old
                role: reviewer
                vendor: claude
                command: claude
                runner: direct
                read_only: true
                args: ["-p"]
                verification:
                  verified_on: "2026-09-01"
                """, "claude-old.yaml");
        RunOverride overlay = RunOverride.fromArgs(new String[] {
                "--use", "review=claude-review", "--model", "review=sonnet", "--effort", "review=high"});
        Profile adapted = overlay.adapt("review", carries, Map.of());
        check.eq("the run's model reaches a profile that passes {{model}}", "sonnet", adapted.model());
        check.eq("and effort still lands on top of it", "high", adapted.effort());
        check.eq("the profile itself is unchanged", "opus", carries.model());
        check.eq("not refused", null, overlay.problem("review", carries, Map.of()));
        check.eq("model(stage) reads the overlay", "sonnet", overlay.model("review"));
        String refusal = overlay.problem("review", silent, Map.of());
        check.that("a profile without {{model}} is refused with the reason",
                refusal != null && refusal.contains("{{model}}") && refusal.contains("--model review=sonnet"));
        check.eq("and is left alone by adapt", null, overlay.adapt("review", silent, Map.of()).model());
        check.that("an id with shell syntax never reaches", RunOverride.fromArgs(new String[] {
                "--model", "review=opus;rm"}).problem("review", carries, Map.of()) != null);

        Map<String, Object> saved = overlay.toMap();
        check.eq("toMap carries the model", "sonnet", nested(saved, "model", "review"));
        check.eq("fromMap restores it", "sonnet", RunOverride.fromMap(saved).model("review"));
        check.contains("toYaml writes it", overlay.toYaml(), "    model: sonnet");
        RunOverride repinned = overlay.merged(RunOverride.fromArgs(new String[] {"--use", "review=codex-review"}));
        check.eq("re-pinning the stage drops a model chosen for the old profile", null, repinned.model("review"));
        RunOverride same = RunOverride.fromArgs(new String[] {"--use", "review=claude-review"}).merged(overlay);
        check.eq("the later overlay's model wins", "sonnet", same.model("review"));

        TaskSpec spec = TaskSpec.parse("""
                version: 1
                id: bakery
                goal: add a level
                risk: medium
                scope: [Assets]
                checks: [compile]
                use:
                  review:
                    profile: claude-review
                    model: sonnet
                """, "task.yaml");
        check.eq("task YAML use.<stage>.model", "sonnet", spec.use().model("review"));

        Profile api = Profile.parse("""
                version: 1
                profile: api-review
                role: reviewer
                runner: api
                connection: example
                model_vendor: anthropic
                model: claude-sonnet
                read_only: true
                """, "api-review.yaml");
        Profile opencode = Profile.parse("""
                version: 1
                profile: oc-impl
                role: implementer
                runner: direct
                harness: opencode
                connection: local
                model_vendor: z-ai
                model: z-ai/glm-5
                read_only: false
                """, "oc-impl.yaml");
        check.that("an API profile cannot take a per-run model", !RunOverride.modelReaches(api, "claude-opus"));
        check.that("the board does not offer one either", !RunOverride.modelChannelOpen(api));
        String apiRefusal = RunOverride.fromArgs(new String[] {"--model", "review=claude-opus"})
                .problem("review", api, Map.of());
        check.contains("the refusal names the verification fingerprint", apiRefusal, "verification fingerprint");
        check.that("an OpenCode harness cannot take a per-run model", !RunOverride.modelReaches(opencode, "glm-6"));
        String openRefusal = RunOverride.fromArgs(new String[] {"--model", "implement=glm-6"})
                .problem("implement", opencode, Map.of());
        check.contains("and says the same for OpenCode", openRefusal, "verification fingerprint");

        String cross = RunOverride.fromArgs(new String[] {"--model", "review=gpt-4o"})
                .problem("review", carries, Map.of());
        check.contains("a model from another developer is refused", cross, "openai");
        check.contains("and names this profile's developer", cross, "anthropic");
        check.eq("and adapt does not apply it", "opus",
                RunOverride.fromArgs(new String[] {"--model", "review=gpt-4o"}).adapt("review", carries, Map.of()).model());
        String openWeight = RunOverride.fromArgs(new String[] {"--model", "review=gpt-oss-120b"})
                .problem("review", carries, Map.of());
        check.contains("open-weight gpt-oss is not treated as OpenAI", openWeight, "cannot be proven");
        check.that("and the refusal does not invent an OpenAI developer",
                openWeight != null && !openWeight.contains("is developed by"));
        String unknownId = RunOverride.fromArgs(new String[] {"--model", "review=widget-9000"})
                .problem("review", carries, Map.of());
        check.contains("an unknown model id is refused for a reviewer", unknownId, "cannot be proven");
        check.that("and is not assumed to be another developer",
                unknownId != null && !unknownId.contains("is developed by"));
        Profile agy = Profile.parse("""
                version: 1
                profile: agy-review
                role: reviewer
                vendor: agy
                command: agy
                args: ["--model", "{{model}}"]
                read_only: true
                """, "agy-review.yaml");
        check.eq("agy is google, so a gemini model reaches", null,
                RunOverride.fromArgs(new String[] {"--model", "review=gemini-2.5-pro"}).problem("review", agy, Map.of()));
        check.that("and a gpt model does not",
                RunOverride.fromArgs(new String[] {"--model", "review=gpt-4o"}).problem("review", agy, Map.of())
                        .contains("openai"));

        Profile local = Profile.parse("""
                version: 1
                profile: local-claude
                role: reviewer
                vendor: claude
                model: opus
                runner: local
                endpoint: http://127.0.0.1:11434/v1/chat/completions
                """, "local-claude.yaml");
        Profile orca = Profile.parse("""
                version: 1
                profile: orca-claude
                role: reviewer
                vendor: claude
                model: opus
                command: claude
                runner: orca
                prompt_delivery: workspace_file
                read_only: true
                verification:
                  verified_on: "2026-09-01"
                """, "orca-claude.yaml");
        check.that("a local profile can take a model from its own developer",
                RunOverride.modelReaches(local, "claude-opus"));
        check.that("an orca profile can too", RunOverride.modelReaches(orca, "claude-sonnet-4"));
        String localCross = RunOverride.fromArgs(new String[] {"--model", "review=openai/gpt-4o"})
                .problem("review", local, Map.of());
        check.contains("a qualified OpenAI model conflicts with a local anthropic profile", localCross, "openai");
        check.contains("and names the local profile developer", localCross, "anthropic");
        String orcaCross = RunOverride.fromArgs(new String[] {"--model", "review=openai/gpt-4o"})
                .problem("review", orca, Map.of());
        check.contains("the same conflict applies to an orca profile", orcaCross, "openai");
        check.that("and the model does not reach either runner",
                !RunOverride.modelReaches(local, "openai/gpt-4o")
                        && !RunOverride.modelReaches(orca, "openai/gpt-4o"));
        check.that("API profiles stay fully refused", !RunOverride.modelReaches(api, "claude-opus"));
        check.that("OpenCode profiles stay fully refused", !RunOverride.modelReaches(opencode, "glm-6"));

        Profile minimax = Profile.parse("""
                version: 1
                profile: minimax-review
                role: reviewer
                vendor: minimax
                command: minimax
                args: ["--model", "{{model}}"]
                read_only: true
                """, "minimax-review.yaml");
        check.eq("minimax/minimax-m2 reaches a minimax profile", null,
                RunOverride.fromArgs(new String[] {"--model", "review=minimax/minimax-m2"})
                        .problem("review", minimax, Map.of()));
        check.contains("and conflicts with an anthropic profile",
                RunOverride.fromArgs(new String[] {"--model", "review=minimax/minimax-m2"})
                        .problem("review", carries, Map.of()), "minimax");
        Profile grok = Profile.parse("""
                version: 1
                profile: grok-review
                role: reviewer
                vendor: grok
                command: grok
                args: ["--model", "{{model}}"]
                read_only: true
                """, "grok-review.yaml");
        check.eq("xai/ maps to x-ai and reaches a grok profile", null,
                RunOverride.fromArgs(new String[] {"--model", "review=xai/grok-4"})
                        .problem("review", grok, Map.of()));
        Profile zai = Profile.parse("""
                version: 1
                profile: zai-review
                role: reviewer
                vendor: z-ai
                command: zai
                args: ["--model", "{{model}}"]
                read_only: true
                """, "zai-review.yaml");
        check.eq("zhipu/ maps to z-ai", null,
                RunOverride.fromArgs(new String[] {"--model", "review=zhipu/glm-4.6"})
                        .problem("review", zai, Map.of()));
        String unknownNamespace = RunOverride.fromArgs(new String[] {"--model", "review=acme/sonnet-fast"})
                .problem("review", carries, Map.of());
        check.contains("an unknown qualifier is not guessed from the leaf", unknownNamespace, "cannot be proven");
        check.that("and does not claim the leaf is Anthropic",
                unknownNamespace != null && !unknownNamespace.contains("anthropic")
                        && !unknownNamespace.contains("is developed by"));
        String alias = RunOverride.fromArgs(new String[] {"--model", "review=sonnet-fast"})
                .problem("review", carries, Map.of());
        check.contains("a provider alias is not a well-formed family id", alias, "cannot be proven");
        check.that("sonnet-fast is not credited as Anthropic",
                alias != null && !alias.contains("is developed by"));
        check.contains("a qualified openai/gpt-oss id uses the qualifier",
                RunOverride.fromArgs(new String[] {"--model", "review=openai/gpt-oss-120b"})
                        .problem("review", carries, Map.of()), "openai");
        check.contains("a nested router prefix uses the developer segment",
                RunOverride.fromArgs(new String[] {"--model", "review=openrouter/openai/gpt-4o"})
                        .problem("review", carries, Map.of()), "openai");
        check.contains("proxy and models prefixes fall through the same way",
                RunOverride.fromArgs(new String[] {"--model", "review=proxy/models/openai/gpt-4o"})
                        .problem("review", carries, Map.of()), "openai");
        Profile openaiReview = Profile.parse("""
                version: 1
                profile: openai-review
                role: reviewer
                vendor: openai
                model: gpt-4o
                command: codex
                args: ["--model", "{{model}}"]
                read_only: true
                """, "openai-review.yaml");
        check.eq("openrouter/openai/gpt-4o reaches an OpenAI reviewer", null,
                RunOverride.fromArgs(new String[] {"--model", "review=openrouter/openai/gpt-4o"})
                        .problem("review", openaiReview, Map.of()));
        check.eq("a well-formed claude id still reaches", null,
                RunOverride.fromArgs(new String[] {"--model", "review=claude-opus-4-6-thinking"})
                        .problem("review", carries, Map.of()));
        check.eq("fable native Claude alias resolves to anthropic", "anthropic",
                dev.oseer.config.ModelDeveloper.of("fable"));
        check.eq("fable reaches a native Anthropic reviewer", null,
                RunOverride.fromArgs(new String[] {"--model", "review=fable"})
                        .problem("review", carries, Map.of()));
        check.eq("opus/sonnet/haiku native Claude aliases reach a native Anthropic reviewer", null,
                RunOverride.fromArgs(new String[] {"--model", "review=haiku"})
                        .problem("review", carries, Map.of()));
        check.eq("sonnet-4 is a family id", null,
                RunOverride.fromArgs(new String[] {"--model", "review=sonnet-4"})
                        .problem("review", carries, Map.of()));
        check.contains("claude-fast is an alias, not a family id",
                RunOverride.fromArgs(new String[] {"--model", "review=claude-fast"})
                        .problem("review", carries, Map.of()), "cannot be proven");
        Profile qwen = Profile.parse("""
                version: 1
                profile: qwen-review
                role: reviewer
                vendor: qwen
                command: qwen
                args: ["--model", "{{model}}"]
                read_only: true
                """, "qwen-review.yaml");
        check.eq("qwen2.5 is the qwen family", null,
                RunOverride.fromArgs(new String[] {"--model", "review=qwen2.5"})
                        .problem("review", qwen, Map.of()));
        Profile llama = Profile.parse("""
                version: 1
                profile: llama-review
                role: reviewer
                vendor: llama
                command: llama
                args: ["--model", "{{model}}"]
                read_only: true
                """, "llama-review.yaml");
        check.eq("llama-3.1 maps to meta-llama", null,
                RunOverride.fromArgs(new String[] {"--model", "review=llama-3.1"})
                        .problem("review", llama, Map.of()));
        check.eq("grok-code-fast-1 is x-ai", "x-ai", dev.oseer.config.ModelDeveloper.of("grok-code-fast-1"));
        check.eq("deepseek-chat is deepseek", "deepseek", dev.oseer.config.ModelDeveloper.of("deepseek-chat"));
        check.eq("deepseek-reasoner is deepseek", "deepseek", dev.oseer.config.ModelDeveloper.of("deepseek-reasoner"));
        check.eq("deepseek-coder is deepseek", "deepseek", dev.oseer.config.ModelDeveloper.of("deepseek-coder"));
        check.eq("gemini-pro is google", "google", dev.oseer.config.ModelDeveloper.of("gemini-pro"));
        check.eq("gemini-flash is google", "google", dev.oseer.config.ModelDeveloper.of("gemini-flash"));
        check.eq("gemini-pro-latest is google", "google", dev.oseer.config.ModelDeveloper.of("gemini-pro-latest"));
        check.eq("codex-mini-latest is openai", "openai", dev.oseer.config.ModelDeveloper.of("codex-mini-latest"));
        check.eq("qwen-plus is qwen", "qwen", dev.oseer.config.ModelDeveloper.of("qwen-plus"));
        check.eq("qwen-max is qwen", "qwen", dev.oseer.config.ModelDeveloper.of("qwen-max"));
        check.eq("qwen-turbo is qwen", "qwen", dev.oseer.config.ModelDeveloper.of("qwen-turbo"));
        check.eq("qwen-coder is qwen", "qwen", dev.oseer.config.ModelDeveloper.of("qwen-coder"));
        check.eq("glm-air is z-ai", "z-ai", dev.oseer.config.ModelDeveloper.of("glm-air"));
        check.eq("minimax-text-01 is minimax", "minimax", dev.oseer.config.ModelDeveloper.of("minimax-text-01"));
        check.eq("an unknown namespace stays unproven", null, dev.oseer.config.ModelDeveloper.of("widget-9000"));
        check.eq("custom/foo stays unproven", null, dev.oseer.config.ModelDeveloper.of("custom/foo"));
        Profile genericWriter = Profile.parse("""
                version: 1
                profile: local-writer
                role: implementer
                vendor: local
                command: local
                args: ["--model", "{{model}}"]
                read_only: false
                """, "local-writer.yaml");
        check.contains("a generic vendor refuses an unproven writer override",
                RunOverride.fromArgs(new String[] {"--model", "implement=widget-9000"})
                        .problem("implement", genericWriter, Map.of()), "generic vendor");
        check.eq("a proven model reaches a generic-vendor writer", null,
                RunOverride.fromArgs(new String[] {"--model", "implement=anthropic/claude-opus-4-6"})
                        .problem("implement", genericWriter, Map.of()));
        java.util.Map<String, Object> stamped = new java.util.LinkedHashMap<>();
        stamped.put("vendor", "local");
        dev.oseer.config.ModelDeveloper.applyWriterDeveloper(stamped, "llama", "anthropic/claude-opus-4-6", "local");
        check.eq("the attempt records the model developer, not the generic vendor", "anthropic", stamped.get("vendor"));
        java.util.Map<String, Object> unprovenAttempt = new java.util.LinkedHashMap<>();
        unprovenAttempt.put("vendor", "anthropic");
        dev.oseer.config.ModelDeveloper.applyWriterDeveloper(unprovenAttempt, "opus", "widget-9000", "anthropic");
        check.eq("an unproven writer override drops the vendor", null, unprovenAttempt.get("vendor"));
        check.eq("and marks the attempt unproven", true, unprovenAttempt.get("developer_unproven"));
        Profile mistral = Profile.parse("""
                version: 1
                profile: mistral-review
                role: reviewer
                vendor: mistral
                command: mistral
                args: ["--model", "{{model}}"]
                read_only: true
                """, "mistral-review.yaml");
        check.eq("mistral-large is mistralai", null,
                RunOverride.fromArgs(new String[] {"--model", "review=mistral-large"})
                        .problem("review", mistral, Map.of()));
        check.eq("an unqualified minimax leaf reaches a minimax profile", null,
                RunOverride.fromArgs(new String[] {"--model", "review=minimax-m2"})
                        .problem("review", minimax, Map.of()));
        check.eq("codex-mini is OpenAI and reaches a codex profile", null,
                RunOverride.fromArgs(new String[] {"--model", "review=codex-mini"})
                        .problem("review", openaiReview, Map.of()));
        for (String vendor : new String[] {"local", "ollama", "custom"}) {
            Profile generic = Profile.parse("""
                    version: 1
                    profile: generic-review
                    role: reviewer
                    vendor: %s
                    model: local-model
                    command: runner
                    args: ["--model", "{{model}}"]
                    read_only: true
                    """.formatted(vendor), "generic-review.yaml");
            String genericRefusal = RunOverride.fromArgs(new String[] {"--model", "review=claude-opus"})
                    .problem("review", generic, Map.of());
            check.contains("a " + vendor + " profile cannot prove a reviewer developer",
                    genericRefusal, "cannot be proven");
        }
        Profile writer = Profile.parse("""
                version: 1
                profile: claude-impl
                role: implementer
                vendor: claude
                model: opus
                command: claude
                args: ["--model", "{{model}}"]
                read_only: false
                """, "claude-impl.yaml");
        check.eq("a writer may take an unknown model id", null,
                RunOverride.fromArgs(new String[] {"--model", "implement=widget-9000"})
                        .problem("implement", writer, Map.of()));
        check.contains("a writer still cannot change developer",
                RunOverride.fromArgs(new String[] {"--model", "implement=gpt-4o"})
                        .problem("implement", writer, Map.of()), "openai");
    }


    /** The overlay a `--conductor` run leaves behind is the overlay its inner run reads. */
    private void survivesTheProcessHop(Check check) {
        RunOverride typed = RunOverride.fromArgs(new String[] {
                "--use", "review-second=claude-review",
                "--effort", "review-second=xhigh",
                "--host", "look=orca"});
        RunOverride read = RunOverride.fromMap(typed.toMap());
        check.eq("pin survives", "claude-review", nested(read.toMap(), "profile", "review-second"));
        check.eq("effort survives", "xhigh", nested(read.toMap(), "effort", "review-second"));
        check.eq("host survives", "orca", nested(read.toMap(), "host", "look"));
        check.that("an absent file is no overlay", RunOverride.fromMap(Map.of()).isEmpty());
        check.that("and the block round-trips into a contract",
                typed.toYaml().contains("use:") && typed.toYaml().contains("profile: claude-review"));
    }

    private void agentEvidenceNeedsNoBrowserScenario(Check check) {
        TaskSpec spec = TaskSpec.parse("""
                version: 1
                id: bakery
                goal: add a level
                risk: medium
                scope: [Assets]
                checks: [compile]
                visual_qa:
                  required: true
                  evidence: agent
                  scenarios:
                    - "play Bakery and photograph the hop"
                """, "task.yaml");
        check.that("agent evidence is required without a viewport grammar", spec.visualQa().required());
        check.that("and names the agent camera", spec.visualQa().agentEvidence());
        TaskSpec bare = TaskSpec.parse("""
                version: 1
                id: bakery
                goal: add a level
                risk: medium
                scope: [Assets]
                checks: [compile]
                visual_qa:
                  required: true
                  evidence: agent
                """, "task.yaml");
        check.that("prose scenarios are optional for an agent camera",
                bare.visualQa().required() && bare.visualQa().scenarios().isEmpty());
        check.rejects("harness still needs a scenario", "scenarios must not be empty",
                () -> TaskSpec.parse("""
                        version: 1
                        id: bakery
                        goal: add a level
                        risk: medium
                        scope: [Assets]
                        checks: [compile]
                        visual_qa:
                          required: true
                        """, "task.yaml"));
    }

    private void agentEvidenceRewritesTheChain(Check check) {
        Workflow policy = Workflow.builtIn();
        check.that("the documented chain still has a browser harness",
                policy.stages().stream().anyMatch(stage ->
                        stage.kind() == Workflow.Kind.VISUAL_HARNESS));
        Workflow agent = policy.forAgentEvidence();
        check.that("a Unity task does not pay for CDP",
                agent.stages().stream().noneMatch(stage ->
                        stage.kind() == Workflow.Kind.VISUAL_HARNESS));
        Workflow.Stage look = agent.stages().stream()
                .filter(stage -> "visual_qa".equals(stage.role()))
                .findFirst().orElseThrow();
        check.that("the visual role takes its own pictures", look.acquiresEvidence());
        check.eq("and does not point at a harness that is not there", null, look.sees());
    }

    private void bumpRunIds(Check check) {
        check.eq("trailing number", "bakery-4", ContinuationClaim.bumpRunId("bakery-3"));
        check.eq("no number", "run-abc-2", ContinuationClaim.bumpRunId("run-abc"));
    }

    private static Object nested(Map<String, Object> map, String a, String b) {
        Object inner = map.get(a);
        return inner instanceof Map<?, ?> nested ? nested.get(b) : null;
    }
}
