package dev.oseer;

import dev.oseer.config.Policy;
import dev.oseer.config.Profile;
import dev.oseer.role.RoleResolver;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.util.LinkedHashMap;
import java.util.Map;

public final class RoleResolverTest implements Suite {
    @Override public String name() { return "role-resolver"; }

    @Override public void run(Check check) throws Exception {
        Policy policy = Policy.parse("""
                version: 1
                roles:
                  reviewer:
                    profiles: [grok, claude, codex]
                    strategy: rotate
                    require_independent_vendor: true
                review:
                  required_for_risk: [medium, high]
                """, "policy.yaml");
        Map<String, Profile> profiles = new LinkedHashMap<>();
        profiles.put("grok", profile("grok", "grok", "2026-08-26"));
        profiles.put("claude", profile("claude", "anthropic", "2026-08-26"));
        profiles.put("codex", profile("codex", "openai", "2026-08-26"));

        RoleResolver resolver = new RoleResolver();
        RoleResolver.Resolution first = resolver.resolve("reviewer", policy, profiles,
                "openai", 0, profile -> true);
        check.eq("independent vendor selected", "grok", first.selected().name());
        check.eq("same vendor is rejected", "same_vendor_as_writer", first.rejected().get("codex"));
        RoleResolver.Resolution rotated = resolver.resolve("reviewer", policy, profiles,
                "openai", 1, profile -> true);
        check.eq("rotation is deterministic", "claude", rotated.selected().name());
        RoleResolver.Resolution fallback = resolver.resolve("reviewer", policy, profiles,
                "openai", 0, profile -> !profile.name().equals("grok"));
        check.eq("unavailable profile is skipped", "claude", fallback.selected().name());

        RoleResolver.Resolution second = resolver.resolve("reviewer", policy, profiles,
                RoleResolver.Writers.of("openai"), 1, profile -> true,
                java.util.Set.of(), java.util.Set.of(), java.util.Set.of(), java.util.Set.of("grok"));
        check.eq("a later reviewer stage does not reuse the first profile", "claude", second.selected().name());
        check.eq("and names why grok is out", "already_reviewed_this_run", second.rejected().get("grok"));
        Policy tight = Policy.parse("""
                version: 1
                roles:
                  reviewer:
                    profiles: [codex, grok]
                    strategy: rotate
                    require_independent_vendor: true
                """, "tight.yaml");
        check.rejects("one remaining independent reviewer is not a second opinion",
                "no eligible profile",
                () -> resolver.resolve("reviewer", tight, profiles,
                        RoleResolver.Writers.of("openai"), 1, profile -> true,
                        java.util.Set.of(), java.util.Set.of(), java.util.Set.of(), java.util.Set.of("grok")));

        profiles.put("claude", profile("claude", "anthropic", null));
        check.rejects("independence and verification fail closed", "no eligible profile", () ->
                resolver.resolve("reviewer", policy, profiles, "openai", 0,
                        profile -> !profile.name().equals("grok")));

        profiles.put("claude", profile("claude", "anthropic", "2026-08-26"));
        writerSetChecks(check, resolver, policy, profiles);
        writableJudgeChecks(check, resolver);
        planReviewerIndependenceChecks(check, resolver);
        profiles.put("local-only", Profile.parse("""
                version: 1
                profile: local-only
                role: reviewer
                vendor: local
                command: ollama
                runner: local
                endpoint: http://127.0.0.1:11434/v1/chat/completions
                verification:
                  verified_on: "2026-08-27"
                """, "local-only.yaml"));
        Policy localPolicy = Policy.parse("""
                version: 1
                roles:
                  reviewer:
                    profiles: [local-only]
                    strategy: first
                """, "policy.yaml");
        RoleResolver.Resolution local = resolver.resolve("reviewer", localPolicy, profiles,
                null, 0, profile -> true);
        check.eq("a local runner is eligible, not skipped as unimplemented",
                "local-only", local.selected().name());
        check.eq("and is not rewritten as a direct CLI", "local", local.selected().runner());

        Policy visualPolicy = Policy.parse("""
                version: 1
                roles:
                  visual_qa:
                    profiles: [eyes]
                    strategy: first
                """, "policy.yaml");
        profiles.put("eyes", visualProfile(false));
        try {
            resolver.resolve("visual_qa", visualPolicy, profiles, null, 0, profile -> true);
            check.that("unverified vision is not eligible", false);
        } catch (RoleResolver.Unresolvable failure) {
            check.eq("unverified vision has a capability-specific reason",
                    "vision_capability_unverified", failure.rejected().get("eyes"));
        }
        profiles.put("eyes", visualProfile(true));
        check.eq("verified workspace-file vision is eligible", "eyes",
                resolver.resolve("visual_qa", visualPolicy, profiles, null, 0, profile -> true)
                        .selected().name());
        effectiveDeveloperChecks(check, policy, profiles);
    }

    /**
     * A per-run model does not rewrite the saved vendor. Assurance has to be asked with the
     * developer of the model that will run, or a local profile looks independent of everyone.
     */
    private void effectiveDeveloperChecks(Check check, Policy policy, Map<String, Profile> profiles) {
        Policy.RoleSpec reviewer = policy.roles().get("reviewer");
        Profile local = profiles.get("local-only");
        RoleResolver.Writers openai = RoleResolver.Writers.of("openai");
        check.eq("a generic local reviewer cannot prove independence from a writer",
                "refused:model_developer_unproven",
                RoleResolver.assuranceOf(reviewer, local, profiles, openai));
        check.eq("a local writer does not credit an anthropic reviewer as independent",
                RoleResolver.UNPROVEN,
                RoleResolver.assuranceOf(reviewer, profiles.get("claude"), profiles,
                        RoleResolver.Writers.of("local")));
        for (String generic : new String[] {"local", "ollama", "openrouter", "custom", "unknown"}) {
            check.eq(generic + " writer never credits anthropic reviewer as independent",
                    RoleResolver.UNPROVEN,
                    RoleResolver.assuranceOf(reviewer, profiles.get("claude"), profiles,
                            RoleResolver.Writers.of(generic)));
        }
        RoleResolver.Writers partialAnthropic = new RoleResolver.Writers(
                java.util.Set.of("anthropic"), java.util.Set.of(), false, false);
        check.eq("a known writer is still refused even when full provenance is unknown",
                "refused:same_vendor_as_writer",
                RoleResolver.assuranceOf(reviewer, profiles.get("claude"), profiles, partialAnthropic));
        check.eq("another vendor over partial unknown provenance stays unproven",
                RoleResolver.UNPROVEN,
                RoleResolver.assuranceOf(reviewer, profiles.get("codex"), profiles, partialAnthropic));
        check.eq("the model that will run is the writer, so the reading is refused",
                "refused:same_vendor_as_writer",
                RoleResolver.assuranceOf(reviewer, local, profiles, openai, "openai"));
        check.eq("a proven other developer stays independent", RoleResolver.INDEPENDENT,
                RoleResolver.assuranceOf(reviewer, local, profiles, openai, "anthropic"));
        check.eq("a blank developer is refused", "refused:model_developer_unproven",
                RoleResolver.assuranceOf(reviewer, local, profiles, openai, " "));
        check.eq("a null developer is refused", "refused:model_developer_unproven",
                RoleResolver.assuranceOf(reviewer, local, profiles, RoleResolver.Writers.NONE, null));
        RoleResolver.Writers unknown = new RoleResolver.Writers(java.util.Set.of(), java.util.Set.of(), false, false);
        check.eq("unknown writers stay unproven when the model developer is proven", RoleResolver.UNPROVEN,
                RoleResolver.assuranceOf(reviewer, profiles.get("claude"), profiles, unknown, "anthropic"));
        check.that("agy and google are one vendor",
                new RoleResolver.Writers(java.util.Set.of("agy"), java.util.Set.of(), true, false).contains("google"));
        check.that("antigravity is google too",
                new RoleResolver.Writers(java.util.Set.of("antigravity"), java.util.Set.of(), true, false).contains("google"));
        check.that("zhipu is z-ai",
                new RoleResolver.Writers(java.util.Set.of("zhipu"), java.util.Set.of(), true, false).contains("z-ai"));
        check.that("llama is meta-llama",
                new RoleResolver.Writers(java.util.Set.of("llama"), java.util.Set.of(), true, false).contains("meta-llama"));
        check.that("mistral is mistralai",
                new RoleResolver.Writers(java.util.Set.of("mistral"), java.util.Set.of(), true, false).contains("mistralai"));
        check.eq("canonical vendor agrees for agy", "google", Profile.canonicalVendor("agy"));
        check.eq("canonical vendor agrees for zhipu", "z-ai", Profile.canonicalVendor("zhipu"));
        check.eq("canonical vendor agrees for llama", "meta-llama", Profile.canonicalVendor("llama"));
        check.eq("canonical vendor agrees for mistral", "mistralai", Profile.canonicalVendor("mistral"));
    }

    /**
     * Independence is measured against everyone who wrote the candidate, and a same-vendor
     * reading is admitted only as the pair the operator declared, labelled for what it is.
     */
    private void writerSetChecks(Check check, RoleResolver resolver, Policy policy,
                                 Map<String, Profile> profiles) throws Exception {
        RoleResolver.Writers two = new RoleResolver.Writers(
                java.util.Set.of("openai", "grok"), java.util.Set.of(), true, false);
        RoleResolver.Resolution left = resolver.resolve("reviewer", policy, profiles, two, 0,
                profile -> true, java.util.Set.of());
        check.eq("a reader must differ from every writer, not only the last one", "claude",
                left.selected().name());
        check.eq("both writers' vendors are refused", "same_vendor_as_writer",
                left.rejected().get("grok"));
        check.eq("and the reading is labelled independent", RoleResolver.INDEPENDENT,
                left.assurance());

        RoleResolver.Writers unknown = new RoleResolver.Writers(
                java.util.Set.of(), java.util.Set.of(), false, false);
        RoleResolver.Resolution unproven = resolver.resolve("reviewer", policy, profiles, unknown,
                0, profile -> true, java.util.Set.of());
        check.eq("an unknown writer set refuses nobody", "grok", unproven.selected().name());
        check.eq("and denies the label instead", RoleResolver.UNPROVEN, unproven.assurance());

        Policy permissive = Policy.parse("""
                version: 1
                roles:
                  reviewer:
                    profiles: [codex]
                    strategy: first
                    require_independent_vendor: false
                """, "policy.yaml");
        RoleResolver.Writers openai = new RoleResolver.Writers(
                java.util.Set.of("openai"), java.util.Set.of("codex-writer"), true, true);
        check.rejects("a permissive policy no longer admits any same-vendor reader",
                "shares_vendor_with_writer", () ->
                resolver.resolve("reviewer", permissive, profiles, openai, 0, profile -> true,
                        java.util.Set.of()));

        check.rejects("a strict policy cannot also declare a peer pair", "conflict", () ->
                Policy.parse("""
                        version: 1
                        roles:
                          reviewer:
                            profiles: [codex]
                            strategy: first
                            require_independent_vendor: true
                            same_vendor_peer: { implementer: codex-writer, reviewer: codex }
                        """, "policy.yaml"));

        Policy paired = Policy.parse("""
                version: 1
                roles:
                  reviewer:
                    profiles: [codex]
                    strategy: first
                    require_independent_vendor: false
                    same_vendor_peer: { implementer: codex-writer, reviewer: codex }
                """, "policy.yaml");
        Map<String, Profile> withWriter = new LinkedHashMap<>(profiles);
        withWriter.put("codex", modelled("codex", "openai", "reviewer", "gpt-6-astra", true));
        withWriter.put("codex-writer", modelled("codex-writer", "openai", "implementer", "gpt-6-sol", false));
        RoleResolver.Resolution peer = resolver.resolve("reviewer", paired, withWriter, openai, 0,
                profile -> true, java.util.Set.of());
        check.eq("the declared pair is admitted", "codex", peer.selected().name());
        check.eq("as a same-vendor peer, never as independent", RoleResolver.SAME_VENDOR_PEER,
                peer.assurance());
        // B3: effective per-run models must differ, not merely the saved roster pair.
        Policy.RoleSpec peerSpec = paired.roles().get("reviewer");
        Profile overriddenReviewer = withWriter.get("codex").withModel("gpt-6-sol");
        RoleResolver.Writers recordedWriter = openai.withModels(java.util.Set.of("gpt-6-sol"), true);
        check.eq("reviewer overridden to writer model cannot earn same_vendor_peer",
                "refused:peer_same_model_as_writer",
                RoleResolver.assuranceOf(peerSpec, overriddenReviewer, withWriter, recordedWriter, "openai"));
        RoleResolver.Writers writerOverriddenToReviewer = openai.withModels(java.util.Set.of("gpt-6-astra"), true);
        check.eq("writer overridden to reviewer model cannot earn same_vendor_peer",
                "refused:peer_same_model_as_writer",
                RoleResolver.assuranceOf(peerSpec, withWriter.get("codex"), withWriter,
                        writerOverriddenToReviewer, "openai"));
        RoleResolver.Writers writerQualifiedSameModel = openai.withModels(
                java.util.Set.of("openai/gpt-6-astra"), true);
        check.eq("qualified prefix on writer model still matches reviewer model",
                "refused:peer_same_model_as_writer",
                RoleResolver.assuranceOf(peerSpec, withWriter.get("codex"), withWriter,
                        writerQualifiedSameModel, "openai"));
        RoleResolver.Writers writerModelUnknown = openai.withModels(java.util.Set.of(), false);
        check.eq("unproven writer model cannot earn same_vendor_peer",
                "refused:peer_same_model_as_writer",
                RoleResolver.assuranceOf(peerSpec, withWriter.get("codex"), withWriter,
                        writerModelUnknown, "openai"));
        RoleResolver.Writers distinctOverride = openai.withModels(java.util.Set.of("gpt-6-x"), true);
        check.eq("distinct effective models still earn same_vendor_peer",
                RoleResolver.SAME_VENDOR_PEER,
                RoleResolver.assuranceOf(peerSpec, withWriter.get("codex").withModel("gpt-6-y"),
                        withWriter, distinctOverride, "openai"));
        // B3: native aliases vs concrete models (e.g. opus vs claude-opus-4-6) and catalog alias resolution.
        Policy claudePaired = Policy.parse("""
                version: 1
                roles:
                  reviewer:
                    profiles: [claude-rev]
                    strategy: first
                    require_independent_vendor: false
                    same_vendor_peer: { implementer: claude-writer, reviewer: claude-rev }
                """, "policy.yaml");
        Map<String, Profile> claudeProfiles = new LinkedHashMap<>();
        claudeProfiles.put("claude-writer", modelled("claude-writer", "anthropic", "implementer", "claude-opus-4-6", false));
        claudeProfiles.put("claude-rev", modelled("claude-rev", "anthropic", "reviewer", "claude-sonnet-4-6", true));
        Policy.RoleSpec claudeSpec = claudePaired.roles().get("reviewer");
        RoleResolver.Writers claudeOpusWriter = new RoleResolver.Writers(
                java.util.Set.of("anthropic"), java.util.Set.of("claude-writer"), true, true,
                java.util.Set.of("claude-opus-4-6"), true);
        check.eq("native alias opus vs concrete claude-opus-4-6 cannot earn same_vendor_peer",
                "refused:peer_same_model_as_writer",
                RoleResolver.assuranceOf(claudeSpec, claudeProfiles.get("claude-rev").withModel("opus"),
                        claudeProfiles, claudeOpusWriter, "anthropic"));
        RoleResolver.Writers claudeAliasWriter = new RoleResolver.Writers(
                java.util.Set.of("anthropic"), java.util.Set.of("claude-writer"), true, true,
                java.util.Set.of("opus"), true);
        check.eq("concrete claude-opus-4-6 reviewer vs alias opus writer cannot earn same_vendor_peer",
                "refused:peer_same_model_as_writer",
                RoleResolver.assuranceOf(claudeSpec, claudeProfiles.get("claude-rev").withModel("claude-opus-4-6"),
                        claudeProfiles, claudeAliasWriter, "anthropic"));
        check.eq("dated snapshot claude-opus-4-6-20260205 matches claude-opus-4-6",
                "refused:peer_same_model_as_writer",
                RoleResolver.assuranceOf(claudeSpec,
                        claudeProfiles.get("claude-rev").withModel("claude-opus-4-6-20260205"),
                        claudeProfiles, claudeOpusWriter, "anthropic"));
        RoleResolver.Writers claudeSonnetWriter = new RoleResolver.Writers(
                java.util.Set.of("anthropic"), java.util.Set.of("claude-writer"), true, true,
                java.util.Set.of("claude-sonnet-4-6"), true);
        check.eq("distinct alias opus vs concrete claude-sonnet-4-6 still earns same_vendor_peer",
                RoleResolver.SAME_VENDOR_PEER,
                RoleResolver.assuranceOf(claudeSpec, claudeProfiles.get("claude-rev").withModel("opus"),
                        claudeProfiles, claudeSonnetWriter, "anthropic"));
        java.nio.file.Path aliasHome = java.nio.file.Files.createTempDirectory("oseer-b3-catalog-");
        java.nio.file.Files.createDirectories(aliasHome.resolve("vendors"));
        java.nio.file.Files.writeString(aliasHome.resolve("vendors/cli-provider-anthropic-catalog.json"),
                dev.oseer.json.Json.write(Map.of("status", "available",
                        "models", java.util.List.of(Map.of(
                                "id", "fable", "resolved_model", "claude-opus-4-6")))));
        dev.oseer.config.UserConfig aliasUser = dev.oseer.config.UserConfig.load(aliasHome);
        check.eq("catalog-resolved alias matching writer concrete model is refused",
                "refused:peer_same_model_as_writer",
                RoleResolver.assuranceOf(claudeSpec, claudeProfiles.get("claude-rev").withModel("fable"),
                        claudeProfiles, claudeOpusWriter, "anthropic", aliasUser));
        check.rejects("but only when the task admits that weaker reading",
                "peer_not_allowed_by_task", () ->
                resolver.resolve("reviewer", paired, withWriter, openai.allowingPeer(false), 0,
                        profile -> true, java.util.Set.of()));
        RoleResolver.Writers twoWriters = new RoleResolver.Writers(
                java.util.Set.of("openai"), java.util.Set.of("codex-writer", "codex-other"), true, true);
        check.rejects("a second profile of the same vendor in the writer set is not the pair",
                "shares_vendor_with_writer", () ->
                resolver.resolve("reviewer", paired, withWriter, twoWriters, 0, profile -> true,
                        java.util.Set.of()));
        withWriter.put("codex-writer", modelled("codex-writer", "openai", "implementer", "gpt-6-astra", false));
        check.rejects("the same model at another effort is not a peer", "peer_pair_invalid", () ->
                resolver.resolve("reviewer", paired, withWriter, openai, 0, profile -> true,
                        java.util.Set.of()));
    }

    /**
     * A reviewer copied from the implementer, {@code read_only: false} left in, the writer's
     * vendor, and a strict policy. The write flag used to skip the independence question
     * altogether: the resolver labelled it {@code none} and it read its own vendor's work.
     */
    private void writableJudgeChecks(Check check, RoleResolver resolver) {
        Policy strict = Policy.parse("""
                version: 1
                roles:
                  reviewer:
                    profiles: [copied-review]
                    strategy: first
                    require_independent_vendor: true
                  visual_qa:
                    profiles: [copied-eyes]
                    strategy: first
                  plan_reviewer:
                    profiles: [copied-plan]
                    strategy: first
                  implementer:
                    profiles: [codex-writer]
                    strategy: first
                """, "policy.yaml");
        Map<String, Profile> roster = new LinkedHashMap<>();
        roster.put("copied-review", modelled("copied-review", "openai", "reviewer", "gpt-6-sol", false));
        roster.put("copied-plan", modelled("copied-plan", "openai", "plan_reviewer", "gpt-6-sol", false));
        roster.put("copied-eyes", Profile.parse("""
                version: 1
                profile: copied-eyes
                role: visual_qa
                vendor: openai
                command: codex
                runner: orca
                read_only: false
                capabilities:
                  vision:
                    delivery: workspace_file
                    verification: required
                verification:
                  verified_on: "2026-08-27"
                """, "copied-eyes.yaml"));
        roster.put("codex-writer", modelled("codex-writer", "openai", "implementer", "gpt-6-sol", false));
        RoleResolver.Writers openai = new RoleResolver.Writers(
                java.util.Set.of("openai"), java.util.Set.of("codex-writer"), true, false);

        for (String role : java.util.List.of("reviewer", "visual_qa", "plan_reviewer")) {
            String name = strict.roles().get(role).profiles().get(0);
            try {
                resolver.resolve(role, strict, roster, openai, 0, profile -> true, java.util.Set.of());
                check.that("a writable " + role + " is refused", false);
            } catch (RoleResolver.Unresolvable refused) {
                check.eq("a writable " + role + " is refused, named, for being writable",
                        RoleResolver.JUDGE_NOT_READ_ONLY, refused.rejected().get(name));
                check.that("which is not an independence reason, so it is not reported as a missing vendor",
                        !refused.onlyIndependence());
            }
            try {
                resolver.resolve(role, strict, roster, RoleResolver.Writers.NONE, 0, profile -> true,
                        java.util.Set.of());
                check.that("with no writer yet a writable " + role + " is still refused", false);
            } catch (RoleResolver.Unresolvable refused) {
                check.eq("with no writer yet a writable " + role + " is still refused",
                        RoleResolver.JUDGE_NOT_READ_ONLY, refused.rejected().get(name));
            }
        }

        roster.put("fixed-review", modelled("fixed-review", "anthropic", "reviewer", "opus", true));
        Policy mixed = Policy.parse("""
                version: 1
                roles:
                  reviewer:
                    profiles: [copied-review, fixed-review]
                    strategy: first
                    require_independent_vendor: true
                """, "policy.yaml");
        RoleResolver.Resolution skipped = resolver.resolve("reviewer", mixed, roster, openai, 0,
                profile -> true, java.util.Set.of());
        check.eq("a read-only reader behind it is chosen instead", "fixed-review", skipped.selected().name());
        check.eq("and the writable one is listed as refused", RoleResolver.JUDGE_NOT_READ_ONLY,
                skipped.rejected().get("copied-review"));
        check.eq("the reading that remains is independent", RoleResolver.INDEPENDENT, skipped.assurance());

        RoleResolver.Resolution writer = resolver.resolve("implementer", strict, roster, openai, 0,
                profile -> true, java.util.Set.of());
        check.eq("a writer is still a writer: no independence question", RoleResolver.NONE, writer.assurance());
    }

    private void planReviewerIndependenceChecks(Check check, RoleResolver resolver) {
        Map<String, Profile> roster = new LinkedHashMap<>();
        roster.put("codex-plan-rev", modelled("codex-plan-rev", "codex", "plan_reviewer", "gpt-5", true));
        roster.put("google-plan-rev", modelled("google-plan-rev", "google", "plan_reviewer", "gemini-2.5-pro", true));
        roster.put("codex-code-rev", modelled("codex-code-rev", "codex", "reviewer", "gpt-5", true));

        Policy strictPlan = Policy.parse("""
                version: 1
                roles:
                  plan_reviewer:
                    profiles: [codex-plan-rev]
                    strategy: first
                    require_independent_vendor: true
                """, "policy.yaml");
        Policy permissivePlan = Policy.parse("""
                version: 1
                roles:
                  plan_reviewer:
                    profiles: [codex-plan-rev]
                    strategy: first
                    require_independent_vendor: false
                  reviewer:
                    profiles: [codex-code-rev]
                    strategy: first
                    require_independent_vendor: false
                """, "policy.yaml");
        Policy strictBoth = Policy.parse("""
                version: 1
                roles:
                  plan_reviewer:
                    profiles: [codex-plan-rev, google-plan-rev]
                    strategy: first
                    require_independent_vendor: true
                """, "policy.yaml");

        RoleResolver.Writers openaiPlanner = new RoleResolver.Writers(
                java.util.Set.of("openai"), java.util.Set.of("codex-plan"), true, false);
        RoleResolver.Writers unknownPlanner = new RoleResolver.Writers(
                java.util.Set.of(), java.util.Set.of("unknown-plan"), false, false);

        try {
            resolver.resolve("plan_reviewer", strictPlan, roster, openaiPlanner, 0, p -> true, java.util.Set.of());
            check.that("strict plan_reviewer refuses same canonical vendor", false);
        } catch (RoleResolver.Unresolvable refused) {
            check.eq("same canonical vendor refused", "same_vendor_as_writer",
                    refused.rejected().get("codex-plan-rev"));
            check.that("refusal is an independence reason", refused.onlyIndependence());
        }

        try {
            resolver.resolve("plan_reviewer", strictPlan, roster, unknownPlanner, 0, p -> true, java.util.Set.of());
            check.that("strict plan_reviewer refuses unknown planner provenance", false);
        } catch (RoleResolver.Unresolvable refused) {
            check.eq("unknown provenance refused under strict policy", "writer_provenance_unknown",
                    refused.rejected().get("codex-plan-rev"));
            check.that("unknown provenance is an independence reason", refused.onlyIndependence());
        }

        RoleResolver.Resolution cross = resolver.resolve(
                "plan_reviewer", strictBoth, roster, openaiPlanner, 0, p -> true, java.util.Set.of());
        check.eq("strict plan_reviewer picks independent vendor", "google-plan-rev", cross.selected().name());
        check.eq("cross-vendor plan review is independent", RoleResolver.INDEPENDENT, cross.assurance());

        RoleResolver.Resolution sameAllowed = resolver.resolve(
                "plan_reviewer", permissivePlan, roster, openaiPlanner, 0, p -> true, java.util.Set.of());
        check.eq("non-strict plan_reviewer preserves single-vendor compatibility",
                "codex-plan-rev", sameAllowed.selected().name());
        check.eq("non-strict same-vendor plan review is honestly labelled same_vendor_unverified",
                RoleResolver.SAME_VENDOR_UNVERIFIED, sameAllowed.assurance());

        RoleResolver.Resolution unknownAllowed = resolver.resolve(
                "plan_reviewer", permissivePlan, roster, unknownPlanner, 0, p -> true, java.util.Set.of());
        check.eq("non-strict unknown provenance stays unproven, never independent",
                RoleResolver.UNPROVEN, unknownAllowed.assurance());

        // Regression check: code reviewer under require_independent_vendor: false without peer pair
        // still refuses same-vendor readers.
        try {
            resolver.resolve("reviewer", permissivePlan, roster, openaiPlanner, 0, p -> true, java.util.Set.of());
            check.that("code reviewer without peer pair still refuses same vendor", false);
        } catch (RoleResolver.Unresolvable refused) {
            check.eq("code reviewer refusal unchanged", "shares_vendor_with_writer",
                    refused.rejected().get("codex-code-rev"));
        }
    }

    private static Profile modelled(String name, String vendor, String role, String model,
                                    boolean readOnly) {
        return Profile.parse("""
                version: 1
                profile: %s
                role: %s
                vendor: %s
                model: %s
                command: %s
                read_only: %s
                verification:
                  verified_on: "2026-08-26"
                """.formatted(name, role, vendor, model, name, readOnly), name + ".yaml");
    }

    private static Profile profile(String name, String vendor, String verifiedOn) {
        String verification = verifiedOn == null ? "" : "  verified_on: \"" + verifiedOn + "\"\n";
        return Profile.parse("""
                version: 1
                profile: %s
                role: reviewer
                vendor: %s
                command: %s
                read_only: true
                verification:
                %s
                """.formatted(name, vendor, name, verification), name + ".yaml");
    }

    private static Profile visualProfile(boolean verified) {
        return Profile.parse("""
                version: 1
                profile: eyes
                role: visual_qa
                vendor: openai
                command: codex
                runner: orca
                capabilities:
                  vision:
                    delivery: workspace_file
                    verification: required
                verification:
                %s
                """.formatted(verified ? "  verified_on: \"2026-08-27\"" :
                "  probe: 'describe a known image'"), "eyes.yaml");
    }
}
