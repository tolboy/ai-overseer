package dev.oseer.run;

import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.util.List;
import java.util.Map;

/** Receipt rules that do not need a full task loop: writer subtasks and the gate fingerprint. */
public final class ReceiptCoverageTest implements Suite {
    @Override public String name() { return "receipt-coverage"; }

    @Override public void run(Check check) throws Exception {
        check.that("an earlier failed subtask is not a passing dispatch",
                !KeptWriterTree.dispatched(List.of(
                        Map.of("step", "implementer", "stage", "implement", "ok", false,
                                "subtask_index", 1L, "subtasks_total", 2L),
                        Map.of("step", "implementer", "stage", "implement", "ok", false,
                                "subtask_index", 2L, "subtasks_total", 2L)),
                        "implement", 2));
        check.that("the last planned subtask may be the one that failed",
                KeptWriterTree.dispatched(List.of(
                        Map.of("step", "implementer", "stage", "implement", "ok", true,
                                "subtask_index", 1L, "subtasks_total", 2L),
                        Map.of("step", "implementer", "stage", "implement", "ok", false,
                                "subtask_index", 2L, "subtasks_total", 2L)),
                        "implement", 2));
        check.that("an earlier writer whose last subtask failed is not covered",
                !KeptWriterTree.dispatched(List.of(
                        Map.of("step", "implementer", "stage", "implement", "ok", true,
                                "subtask_index", 1L, "subtasks_total", 2L),
                        Map.of("step", "implementer", "stage", "implement", "ok", false,
                                "subtask_index", 2L, "subtasks_total", 2L)),
                        "implement", 2, true));
        check.that("a reviewer row with the same stage name is not an implementer receipt",
                !KeptWriterTree.dispatched(List.of(
                        Map.of("step", "reviewer", "stage", "implement", "ok", true)),
                        "implement", 0));
        check.that("a role field names the implementer when step is absent",
                KeptWriterTree.dispatched(List.of(
                        Map.of("role", "implementer", "stage", "implement", "ok", true)),
                        "implement", 0, true));
        Map<String, Object> kept = new java.util.LinkedHashMap<>();
        kept.put("step", "implementer");
        kept.put("stage", "implement");
        kept.put("ok", true);
        kept.put("code", "writer_tree_kept");
        check.that("a kept row is not a dispatch", !KeptWriterTree.dispatched(List.of(kept), "implement", 0));
        check.that("a dry-run row is not a dispatch",
                !KeptWriterTree.dispatched(List.of(
                        Map.of("step", "implementer", "stage", "implement", "ok", true, "dry_run", true)),
                        "implement", 0));
        check.that("a reused row is not a dispatch",
                !KeptWriterTree.dispatched(List.of(
                        Map.of("step", "implementer", "stage", "implement", "ok", true, "reused_from", "old")),
                        "implement", 0));

        Map<String, Object> gates = Map.of("step", "gates", "ok", true, "candidate_fingerprint", "verified");
        check.eq("an ordinary run stays bound to the live tree after a repair", "live-and-different",
                LoopSettlement.fingerprintForSuccess(List.of(gates), "live-and-different", false));
        check.eq("a kept tree uses the fingerprint the gates checked when it still matches", "verified",
                LoopSettlement.fingerprintForSuccess(List.of(gates), "verified", true));
        check.eq("a kept tree does not settle when the verified gate is not the live tree", null,
                LoopSettlement.fingerprintForSuccess(List.of(gates), "live-and-different", true));
        check.eq("a kept tree does not settle when no gates receipt recorded a fingerprint", null,
                LoopSettlement.fingerprintForSuccess(List.of(Map.of("step", "gates", "ok", true)), "live", true));
        check.eq("an ordinary run with no gates receipt still uses the live tree", "live",
                LoopSettlement.fingerprintForSuccess(List.of(Map.of("step", "gates", "ok", true)), "live", false));
        check.eq("a failing gates step does not supply the fingerprint", null,
                LoopSettlement.fingerprintForSuccess(
                        List.of(Map.of("step", "gates", "ok", false, "candidate_fingerprint", "old")), "live", true));
        Map<String, Object> reused = new java.util.LinkedHashMap<>();
        reused.put("step", "gates");
        reused.put("ok", true);
        reused.put("reused_from", "earlier");
        reused.put("candidate_fingerprint", "stale");
        Map<String, Object> dry = Map.of("step", "gates", "ok", true, "dry_run", true,
                "candidate_fingerprint", "preview");
        check.eq("a reused gate row is not the kept-tree receipt", "verified",
                LoopSettlement.fingerprintForSuccess(List.of(gates, reused), "verified", true));
        check.eq("a dry-run gate row is not the kept-tree receipt", "verified",
                LoopSettlement.fingerprintForSuccess(List.of(gates, dry), "verified", true));
        check.eq("only a reused gate row does not settle a kept tree", null,
                LoopSettlement.fingerprintForSuccess(List.of(reused), "stale", true));

        java.util.Map<String, Object> attempt = new java.util.LinkedHashMap<>();
        attempt.put("profile", "local-impl");
        attempt.put("vendor", "anthropic");
        java.util.Map<String, Object> summary = new java.util.LinkedHashMap<>();
        CandidateWriters writers = new CandidateWriters(java.nio.file.Path.of("."), "r", null, "base", summary);
        writers.recordWriterOutcome(new dev.oseer.role.RoleRunner.Outcome(true, "ok", "implementer",
                "local-impl", "local", java.util.Map.of(), null,
                java.util.Map.of("read_only", false, "vendor_attempts", java.util.List.of(attempt))));
        check.eq("a proven writer override is the writer set", java.util.List.of("anthropic"),
                summary.get("writer_vendors"));
        java.util.Map<String, Object> unproven = new java.util.LinkedHashMap<>();
        unproven.put("profile", "local-impl");
        unproven.put("developer_unproven", true);
        java.util.Map<String, Object> unknownSummary = new java.util.LinkedHashMap<>();
        CandidateWriters unknownWriters = new CandidateWriters(java.nio.file.Path.of("."), "r2", null, "base",
                unknownSummary);
        unknownWriters.recordWriterOutcome(new dev.oseer.role.RoleRunner.Outcome(true, "ok", "implementer",
                "local-impl", "local", java.util.Map.of(), null,
                java.util.Map.of("read_only", false, "vendor_attempts", java.util.List.of(unproven))));
        check.eq("an unproven writer override is not a known vendor", java.util.List.of(),
                unknownSummary.get("writer_vendors"));
        check.that("and the provenance stays unknown",
                String.valueOf(unknownSummary.get("writer_provenance")).startsWith("unknown"));

        // B2: generic writer whose saved model equals the dispatched model still resolves
        // developer and keeps provenance unknown so other reviewers are not credited independent.
        java.util.Map<String, Object> sameModelGeneric = new java.util.LinkedHashMap<>();
        sameModelGeneric.put("vendor", "local");
        dev.oseer.config.ModelDeveloper.applyWriterDeveloper(
                sameModelGeneric, "anthropic/claude-opus-4-6", "anthropic/claude-opus-4-6", "local");
        check.eq("saved-model generic writer records model developer", "anthropic",
                sameModelGeneric.get("vendor"));
        check.eq("and keeps developer_unproven true on generic channel", true,
                sameModelGeneric.get("developer_unproven"));

        java.util.Map<String, Object> aliasGeneric = new java.util.LinkedHashMap<>();
        aliasGeneric.put("vendor", "local");
        dev.oseer.config.ModelDeveloper.applyWriterDeveloper(
                aliasGeneric, "gateway-alias", "gateway-alias", "local");
        check.eq("gateway alias on generic writer drops generic vendor", null, aliasGeneric.get("vendor"));
        check.eq("and marks developer_unproven true", true, aliasGeneric.get("developer_unproven"));

        // Reused writer row must honor vendor_attempts and developer_unproven rather than raw vendor.
        java.util.Map<String, Object> reusedSummary = new java.util.LinkedHashMap<>();
        CandidateWriters reusedWriters = new CandidateWriters(java.nio.file.Path.of("."), "r3", null, "base",
                reusedSummary);
        java.util.Map<String, Object> reusedStanding = new java.util.LinkedHashMap<>();
        reusedStanding.put("vendor", "local");
        reusedStanding.put("profile", "local-impl");
        reusedStanding.put("vendor_attempts", java.util.List.of(sameModelGeneric));
        reusedWriters.recordReusedWriter(reusedStanding);
        check.eq("reused generic writer records anthropic from vendor_attempts",
                java.util.List.of("anthropic"), reusedSummary.get("writer_vendors"));
        check.that("reused generic writer keeps provenance unknown",
                !reusedWriters.readersAvoid().known());

        // Writer failover across two attempts records every attempted developer.
        java.util.Map<String, Object> failoverSummary = new java.util.LinkedHashMap<>();
        CandidateWriters failoverWriters = new CandidateWriters(java.nio.file.Path.of("."), "r4", null, "base",
                failoverSummary);
        failoverWriters.recordWriterOutcome(new dev.oseer.role.RoleRunner.Outcome(true, "ok", "implementer",
                "anth-impl", "anthropic", java.util.Map.of(), null,
                java.util.Map.of("read_only", false, "vendor_attempts", java.util.List.of(
                        java.util.Map.of("profile", "codex-impl", "vendor", "openai", "model_requested", "gpt-6-sol"),
                        java.util.Map.of("profile", "anth-impl", "vendor", "anthropic", "model_requested", "opus")))));
        check.eq("failover writer records both attempted developers",
                java.util.List.of("anthropic", "openai"), failoverSummary.get("writer_vendors"));

        // KeptWriterTree.writerWorkProblem refuses a continuation when a policy edit turned an
        // earlier stage from reviewer into implementer.
        java.nio.file.Path tempHome = java.nio.file.Files.createTempDirectory("oseer-rc-policy-");
        java.nio.file.Files.writeString(tempHome.resolve("policy.yaml"), """
                version: 1
                roles:
                  implementer: { profiles: [impl], strategy: first, require_independent_vendor: false }
                  reviewer: { profiles: [rev], strategy: first, require_independent_vendor: true }
                review: { required_for_risk: [medium, high] }
                workflow:
                  stages:
                    - { stage: first, run: role, role: implementer, on_fail: stop }
                    - { stage: second, run: role, role: implementer, on_fail: stop }
                    - { stage: gates, run: machine_gates, on_fail: stop }
                """);
        dev.oseer.config.UserConfig editedUser = dev.oseer.config.UserConfig.load(tempHome);
        dev.oseer.config.TaskSpec.ResolvedTask task = dev.oseer.config.TaskSpec.parse("""
                version: 1
                id: t
                goal: g
                risk: low
                scope: [src]
                acceptance: ['echo ok']
                """, "t.yaml").resolve(dev.oseer.config.ProjectConfig.parse("""
                version: 1
                project: p
                base_ref: HEAD
                checks: { fast: ['echo ok'] }
                """, "project.yaml"), "t.yaml");
        java.util.Map<String, Object> priorWithReviewerAtFirst = java.util.Map.of(
                "environment_block", java.util.Map.of("stage", "second"),
                "steps", java.util.List.of(
                        java.util.Map.of("step", "reviewer", "stage", "first", "ok", true),
                        java.util.Map.of("step", "implementer", "stage", "second", "ok", false)));
        check.that("policy edit changing earlier stage from reviewer to implementer refuses kept tree",
                KeptWriterTree.writerWorkProblem(priorWithReviewerAtFirst,
                        editedUser.policy().workflow(), editedUser, task) != null);

        // B2: configuration conflicts remain unproven even without telemetry.
        java.util.Map<String, Object> mismatchAttempt = new java.util.LinkedHashMap<>();
        mismatchAttempt.put("profile", "google-impl");
        mismatchAttempt.put("vendor", "google");
        mismatchAttempt.put("model_requested", "claude-opus-4-6");
        dev.oseer.config.ModelDeveloper.applyWriterDeveloper(
                mismatchAttempt, "gemini-2.5-pro", "claude-opus-4-6", "google");
        check.eq("saved-vendor vs requested-model mismatch marks developer_unproven",
                true, mismatchAttempt.get("developer_unproven"));
        check.eq("and records both configured developers",
                java.util.List.of("google", "anthropic"), mismatchAttempt.get("overlapping_vendors"));

        // A receipt can mirror the response in its legacy model field as well.
        java.util.Map<String, Object> telemetryAttempt = new java.util.LinkedHashMap<>();
        telemetryAttempt.put("profile", "google-impl");
        telemetryAttempt.put("vendor", "google");
        telemetryAttempt.put("model_requested", "gemini-2.5-pro");
        telemetryAttempt.put("model_reported", "claude-opus-4-6");
        telemetryAttempt.put("model", "claude-opus-4-6");
        dev.oseer.config.ModelDeveloper.applyWriterDeveloper(
                telemetryAttempt, "gemini-2.5-pro", "gemini-2.5-pro", "google");
        check.eq("response telemetry does not change the writer developer", "google", telemetryAttempt.get("vendor"));
        check.eq("response telemetry does not downgrade configured provenance",
                null, telemetryAttempt.get("developer_unproven"));
        java.util.Map<String, Object> telemetrySummary = new java.util.LinkedHashMap<>();
        CandidateWriters telemetryWriters = new CandidateWriters(java.nio.file.Path.of("."), "r-b2-telemetry",
                task, "base", telemetrySummary);
        telemetryWriters.recordWriterOutcome(new dev.oseer.role.RoleRunner.Outcome(true, "ok", "implementer",
                "google-impl", "google", java.util.Map.of(), null,
                java.util.Map.of("read_only", false, "vendor_attempts", java.util.List.of(telemetryAttempt))));
        check.eq("only the configured developer contributes to writer overlap",
                java.util.List.of("google"), telemetrySummary.get("writer_vendors"));
        check.eq("only the requested model is used for peer comparison",
                java.util.List.of("gemini-2.5-pro"), telemetrySummary.get("writer_models"));
        check.that("known developer remains known with mismatched response telemetry",
                telemetryWriters.readersAvoid().known());

        java.util.Map<String, Object> liveSummary = new java.util.LinkedHashMap<>();
        CandidateWriters liveWriters = new CandidateWriters(java.nio.file.Path.of("."), "r-b2-live", task,
                "base", liveSummary);
        liveWriters.recordWriterOutcome(new dev.oseer.role.RoleRunner.Outcome(true, "ok", "implementer",
                "google-impl", "google", java.util.Map.of(), null,
                java.util.Map.of("read_only", false, "vendor_attempts", java.util.List.of(mismatchAttempt))));
        check.eq("live review writer set contains both overlapping developers",
                java.util.List.of("anthropic", "google"), liveSummary.get("writer_vendors"));
        check.eq("live review provenance is unknown_model_developer",
                "unknown_model_developer", liveSummary.get("writer_provenance"));
        check.that("live review writers are marked unknown", !liveWriters.readersAvoid().known());

        dev.oseer.config.Policy.RoleSpec reqIndep = new dev.oseer.config.Policy.RoleSpec(
                "reviewer", java.util.List.of("anth-rev", "google-rev", "openai-rev"),
                "first", true, null, null, java.util.List.of(), false);
        dev.oseer.config.Profile anthRev = dev.oseer.config.Profile.parse("""
                version: 1
                profile: anth-rev
                role: reviewer
                vendor: anthropic
                model: claude-sonnet-4
                read_only: true
                command: claude
                verification: { verified_on: "2026-08-27" }
                """, "anth-rev.yaml");
        dev.oseer.config.Profile googleRev = dev.oseer.config.Profile.parse("""
                version: 1
                profile: google-rev
                role: reviewer
                vendor: google
                model: gemini-2.5-pro
                read_only: true
                command: gemini
                verification: { verified_on: "2026-08-27" }
                """, "google-rev.yaml");
        dev.oseer.config.Profile openaiRev = dev.oseer.config.Profile.parse("""
                version: 1
                profile: openai-rev
                role: reviewer
                vendor: openai
                model: gpt-5
                read_only: true
                command: codex
                verification: { verified_on: "2026-08-27" }
                """, "openai-rev.yaml");
        java.util.Map<String, dev.oseer.config.Profile> revProfiles = java.util.Map.of(
                "anth-rev", anthRev, "google-rev", googleRev, "openai-rev", openaiRev);
        check.eq("anthropic reviewer is refused as same_vendor_as_writer after configured developer mismatch",
                "refused:same_vendor_as_writer",
                dev.oseer.role.RoleResolver.assuranceOf(reqIndep, anthRev, revProfiles, liveWriters.readersAvoid()));
        check.eq("google reviewer is also refused as same_vendor_as_writer",
                "refused:same_vendor_as_writer",
                dev.oseer.role.RoleResolver.assuranceOf(reqIndep, googleRev, revProfiles, liveWriters.readersAvoid()));
        check.eq("third-party reviewer receives unproven, never independent, on conflicting provenance",
                dev.oseer.role.RoleResolver.UNPROVEN,
                dev.oseer.role.RoleResolver.assuranceOf(reqIndep, openaiRev, revProfiles, liveWriters.readersAvoid()));

        // Continuation restores both overlapping developers and unknown provenance from the prior run.
        java.nio.file.Path contRoot = java.nio.file.Files.createTempDirectory("oseer-b2-cont-");
        java.nio.file.Path priorDir = contRoot.resolve(".oseer/runs/r-b2-prior");
        java.nio.file.Files.createDirectories(priorDir);
        liveSummary.put("run_id", "r-b2-prior");
        java.nio.file.Files.writeString(priorDir.resolve("task-run.json"),
                dev.oseer.json.Json.writePretty(liveSummary));
        new dev.oseer.approval.ApprovalStore(contRoot).createFailure(
                "r-b2-prior", task.id(), "reviewer_failed", priorDir.resolve("task-run.json"), "v2:fp-same");
        java.util.Map<String, Object> contSummary = new java.util.LinkedHashMap<>();
        contSummary.put("candidate_fingerprint", "v2:fp-same");
        CandidateWriters contWriters = new CandidateWriters(contRoot, "r-b2-next", task, "base", contSummary);
        contWriters.restore(new TaskLoop.Continuation("r-b2-prior", null, false, false), () -> true);
        check.eq("continuation retains both overlapping writer developers",
                java.util.List.of("anthropic", "google"), contSummary.get("writer_vendors"));
        check.eq("continuation retains unknown_model_developer provenance",
                "unknown_model_developer", contSummary.get("writer_provenance"));
        check.eq("continuation still refuses anthropic reviewer",
                "refused:same_vendor_as_writer",
                dev.oseer.role.RoleResolver.assuranceOf(reqIndep, anthRev, revProfiles, contWriters.readersAvoid()));
        check.eq("continuation still denies independent credit to third-party reviewer",
                dev.oseer.role.RoleResolver.UNPROVEN,
                dev.oseer.role.RoleResolver.assuranceOf(reqIndep, openaiRev, revProfiles, contWriters.readersAvoid()));

        // M1: HostDesktopBlock must preserve internal whitespace inside quoted shell filters.
        dev.oseer.role.RoleRunner.Outcome doubleSpaceBlocked = new dev.oseer.role.RoleRunner.Outcome(
                false, "role_reported_blocked", "implementer", "impl", "implvendor",
                java.util.Map.of(), null,
                java.util.Map.of("blocked_account", java.util.Map.of(
                        "summary", "Screen capture unavailable, Win32 error 6.",
                        "commands_run", java.util.List.of(
                                "dotnet test --filter \"Name=Foo  Bar\" (exit 1): Win32 error 6"))));
        check.eq("quoted filter with two spaces does not match single-space baseline",
                null, HostDesktopBlock.classify(doubleSpaceBlocked, java.util.Map.of(
                        "baseline_ok", true,
                        "baseline_commands", java.util.List.of("dotnet test --filter \"Name=Foo Bar\"")), true));
        check.that("quoted filter with exact verbatim whitespace matches baseline after outer trim",
                HostDesktopBlock.classify(doubleSpaceBlocked, java.util.Map.of(
                        "baseline_ok", true,
                        "baseline_commands", java.util.List.of("  dotnet test --filter \"Name=Foo  Bar\"  ")), true) != null);

        // A DNS failure is not the sandbox's missing desktop, whatever its error number.
        dev.oseer.role.RoleRunner.Outcome dnsBlocked = new dev.oseer.role.RoleRunner.Outcome(
                false, "role_reported_blocked", "implementer", "impl", "implvendor",
                java.util.Map.of(), null,
                java.util.Map.of("blocked_account", java.util.Map.of(
                        "summary", "curl error 6: Could not resolve host",
                        "commands_run", java.util.List.of("npm test (exit 1): curl error 6: Could not resolve host"))));
        check.eq("curl error 6 stays a blocked writer, not a desktop block", null,
                HostDesktopBlock.classify(dnsBlocked, java.util.Map.of(
                        "baseline_ok", true, "baseline_commands", java.util.List.of("npm test")), true));

        // RoleContract legacy continuation fixture: a prior run written with pre-upgrade mistral
        // vendor spelling and legacy connection fingerprint must still reuse its review verdict.
        java.nio.file.Path legacyHome = java.nio.file.Files.createTempDirectory("oseer-rc-mistral-home-");
        java.nio.file.Path legacyProject = java.nio.file.Files.createTempDirectory("oseer-rc-mistral-proj-");
        java.nio.file.Files.createDirectories(legacyHome.resolve("profiles"));
        java.nio.file.Files.createDirectories(legacyHome.resolve("prompts"));
        java.nio.file.Files.createDirectories(legacyHome.resolve("schemas"));
        java.nio.file.Path revPrompt = legacyHome.resolve("prompts/reviewer.md");
        java.nio.file.Path revSchema = legacyHome.resolve("schemas/reviewer.json");
        java.nio.file.Files.writeString(revPrompt, "review prompt\n");
        java.nio.file.Files.writeString(revSchema, "{\"type\":\"object\"}\n");
        new dev.oseer.config.ConnectionCommand(name -> "MISTRAL_KEY".equals(name) ? "test-secret" : null)
                .run(legacyHome, new String[] {"connections", "add", "mistral-conn",
                        "--provider", "custom", "--base-url", "https://api.example.invalid/v1",
                        "--env", "MISTRAL_KEY"});
        String mistralProfileBase = """
                version: 1
                profile: mistral-rev
                role: reviewer
                runner: api
                connection: mistral-conn
                model_vendor: mistral
                model: mistral/mistral-large
                read_only: true
                prompt_template: prompts/reviewer.md
                json_schema: schemas/reviewer.json
                enforce_schema: true
                limits: { wall_clock_minutes: 5, max_output_tokens: 128 }
                """;
        java.nio.file.Files.writeString(legacyHome.resolve("profiles/mistral-rev.yaml"), mistralProfileBase);
        java.nio.file.Files.writeString(legacyHome.resolve("policy.yaml"), """
                version: 1
                roles:
                  implementer: { profiles: [impl], strategy: first, require_independent_vendor: false }
                  reviewer: { profiles: [mistral-rev], strategy: first, require_independent_vendor: true }
                review: { required_for_risk: [medium, high] }
                workflow:
                  stages:
                    - { stage: review, run: role, role: reviewer, on_fail: stop, on_findings: stop }
                """);
        dev.oseer.config.Profile unboundMistral = dev.oseer.config.UserConfig.load(legacyHome).profiles().get("mistral-rev");
        String preUpgradeContractStr = String.join("\n", "api-chat-v1", "api-context-v1",
                unboundMistral.apiConnection().fingerprint(),
                "reviewer", "mistral/mistral-large", "mistral", "128",
                "prompts/reviewer.md", "schemas/reviewer.json", "true", "[]",
                dev.oseer.git.GitRepository.sha256(revPrompt),
                dev.oseer.git.GitRepository.sha256(revSchema));
        String preUpgradeStamp = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256")
                        .digest(preUpgradeContractStr.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        java.nio.file.Files.writeString(legacyHome.resolve("profiles/mistral-rev.yaml"),
                mistralProfileBase + "verification:\n  verified_on: \"2026-10-01\"\n  connection_fingerprint: \""
                        + preUpgradeStamp + "\"\n");
        dev.oseer.config.UserConfig mistralUser = dev.oseer.config.UserConfig.load(legacyHome);
        dev.oseer.config.Workflow mistralWorkflow = mistralUser.policy().workflow();
        dev.oseer.config.Workflow.Stage mistralStage = mistralWorkflow.stages().getFirst();
        java.util.Map<String, Object> oldContract = new java.util.LinkedHashMap<>(dev.oseer.role.RoleContract.of(
                "review", "reviewer", mistralUser.policy().roles().get("reviewer"),
                mistralUser.profiles().get("mistral-rev"), mistralUser));
        oldContract.putAll(dev.oseer.role.RoleContract.routingOf(mistralStage));
        oldContract.put("vendor", "mistral");
        oldContract.put("model_vendor", "mistral");
        oldContract.put("api_connection_fingerprint", preUpgradeStamp);

        java.nio.file.Path priorRunDir = legacyProject.resolve(".oseer/runs/prior-mistral");
        java.nio.file.Files.createDirectories(priorRunDir);
        java.util.Map<String, Object> priorStep = new java.util.LinkedHashMap<>();
        priorStep.put("step", "reviewer");
        priorStep.put("stage", "review");
        priorStep.put("ok", true);
        priorStep.put("profile", "mistral-rev");
        priorStep.put("vendor", "mistral");
        priorStep.put("candidate_fingerprint", "v2:fp-mistral");
        priorStep.put("role_contract", oldContract);
        java.util.Map<String, Object> priorRun = new java.util.LinkedHashMap<>();
        priorRun.put("run_id", "prior-mistral");
        priorRun.put("reason", "budget_exhausted");
        priorRun.put("contract_sha256", "contract-hash-1");
        priorRun.put("acceptance_sha256", "accept-hash-1");
        priorRun.put("steps", java.util.List.of(priorStep));
        java.nio.file.Files.writeString(priorRunDir.resolve("task-run.json"),
                dev.oseer.json.Json.writePretty(priorRun));
        new dev.oseer.approval.ApprovalStore(legacyProject).createFailure(
                "prior-mistral", "t", "budget_exhausted", priorRunDir.resolve("task-run.json"), "v2:fp-mistral");

        java.util.Map<String, Object> reuseSummary = new java.util.LinkedHashMap<>();
        java.util.Map<String, java.util.Map<String, Object>> reusedMistral = new ContinuationEvidence(
                legacyProject, line -> {}).judgements(
                "prior-mistral", "contract-hash-1", "accept-hash-1", "v2:fp-mistral",
                mistralWorkflow, mistralUser, reuseSummary, dev.oseer.config.RunOverride.NONE, java.util.Map.of());
        check.that("continuation reuses pre-upgrade mistral reviewer verdict without decline",
                reusedMistral.containsKey("review") && reuseSummary.get("reuse_declined_by_stage") == null);
    }
}
