package dev.oseer;

import dev.oseer.approval.ApprovalStore;
import dev.oseer.approval.HumanDecision;
import dev.oseer.cli.ApproveEnv;
import dev.oseer.cli.ContractAmendment;
import dev.oseer.config.Profile;
import dev.oseer.config.RunOverride;
import dev.oseer.config.UserConfig;
import dev.oseer.config.UserSetup;
import dev.oseer.git.GitRepository;
import dev.oseer.json.Json;
import dev.oseer.process.ProcessRunner;
import dev.oseer.role.RoleResolver;
import dev.oseer.run.DoCommand;
import dev.oseer.run.PreparationWriterEvidence;
import dev.oseer.config.ConfigLoader;
import dev.oseer.run.TaskLoop;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * PR #2 regression suite:
 * - Blind Round 1 plan-review context (no raw author JSON draft), contract_sha256, and provenance.
 * - Strict vs non-strict plan_reviewer independence in live and --dry-run, including canonical
 *   vendor aliases and unknown provenance refusal.
 * - Amendment inheritance of prior planner vendor and clean rollback on protocol violation.
 * - Verdict/P1 consistency checks before redraft (fail with 0 P1; pass with P1).
 * - RunOverride wired across DoCommand readiness, --dry-run, --draft-only, Preparation, and
 *   TaskLoop / WorkflowAdmission without breaking unknown-stage refusal when preparation is off.
 */
public final class PreparationHardeningTest implements Suite {

    private static final boolean WINDOWS =
            System.getProperty("os.name", "").toLowerCase().contains("win");
    private static final String GOAL = "Create src/result.txt containing ok";

    @Override public String name() { return "preparation-hardening"; }

    @Override public void run(Check check) throws Exception {
        Path sandbox = Files.createTempDirectory("oseer-prep-hardening-");
        try {
            Path home = sandbox.resolve("home");
            new UserSetup().run(home);
            blindR1AndProvenance(check, sandbox, home);
            strictIndependenceLiveAndDryRun(check, sandbox, home);
            permissiveSingleVendorCompatibility(check, sandbox, home);
            verdictConsistencyAndAmendmentRollback(check, sandbox, home);
            amendmentInheritsPriorPlannerProvenance(check, sandbox, home);
            runOverrideThroughPreparationAndLoop(check, sandbox, home);
        } finally {
            deleteTree(sandbox);
        }
    }

    @SuppressWarnings("unchecked")
    private void blindR1AndProvenance(Check check, Path sandbox, Path home) throws Exception {
        writePlannerProfile(home, "plan-codex", "codex", "plan");
        writePlanReviewerProfile(home, "rev-google", "google", "plan-review-pass",
                sandbox.resolve("blind-r1.count"), 1);
        writePolicy(home, List.of("plan-codex"), List.of("rev-google"), true, "stub-impl", "rev-code");

        Path project = sandbox.resolve("blind-r1");
        scaffoldProject(project);
        DoCommand.Outcome out = new DoCommand(new ProcessRunner()).run(
                new DoCommand.Options(project, GOAL, "app", "low", "hello", "prep-blind-1",
                        "HEAD", true, false, false, false, false, true, null, "always"),
                UserConfig.load(home));
        check.that("cross-vendor preparation succeeds", out.ok());

        String r1Context = Files.readString(
                project.resolve(".oseer/runs/prep-blind-1/context/plan-review-1.md"),
                StandardCharsets.UTF_8);
        check.contains("R1 includes compiled contract header", r1Context,
                "The compiled contract you are judging");
        check.that("R1 is blind: omits raw planner draft section",
                !r1Context.contains("first planner's draft") && !r1Context.contains("redraft JSON"));
        check.that("R1 is blind: omits raw planner estimate JSON",
                !r1Context.contains("\"estimate\"") && !r1Context.contains("\"rationale\""));

        Map<String, Object> planReview = (Map<String, Object>) out.report().get("plan_review");
        List<Map<String, Object>> history = (List<Map<String, Object>>) planReview.get("history");
        check.eq("one review round recorded", 1, history.size());
        Map<String, Object> round1 = history.get(0);
        String expectedSha = GitRepository.sha256(project.resolve(".oseer/tasks/hello.yaml"));
        check.eq("round records exact contract_sha256", expectedSha, round1.get("contract_sha256"));
        check.eq("round records planner_profile", "plan-codex", round1.get("planner_profile"));
        check.eq("round records canonical planner_vendor", "openai", round1.get("planner_vendor"));
        check.eq("round records reviewer_profile", "rev-google", round1.get("reviewer_profile"));
        check.eq("round records canonical reviewer_vendor", "google", round1.get("reviewer_vendor"));
        check.eq("round records independent assurance", RoleResolver.INDEPENDENT, round1.get("assurance"));

        Map<String, Object> reviewerReport = Json.parseObject(Files.readString(
                project.resolve(".oseer/runs/prep-blind-1/role-plan_reviewer.json"),
                StandardCharsets.UTF_8));
        check.eq("role report records avoided canonical planner vendor",
                List.of("openai"), reviewerReport.get("avoided_vendors"));
        check.eq("role report records writer_set_known true", true, reviewerReport.get("writer_set_known"));
        check.eq("role report records independent assurance",
                RoleResolver.INDEPENDENT, reviewerReport.get("independence"));

        Path contract = project.resolve(".oseer/tasks/hello.yaml");
        Path obsolete = project.resolve(".oseer/runs/previous-draft/contract-writers.json");
        Files.createDirectories(obsolete.getParent());
        Files.writeString(obsolete, Json.write(Map.of(
                "task_id", "hello", "contract_content_sha256", "obsolete",
                "vendors", List.of("google"), "profiles", List.of("old-planner"), "known", true)));
        RoleResolver.Writers matching = PreparationWriterEvidence.find(project, "hello", contract);
        check.eq("compiled contract keeps its exact writers across runs", Set.of("openai"), matching.vendors());
        check.that("obsolete draft does not weaken exact writer evidence", matching.known());

        Files.writeString(contract, "\n# edited after preparation\n", java.nio.file.StandardOpenOption.APPEND);
        RoleResolver.Writers edited = PreparationWriterEvidence.find(project, "hello", contract);
        check.that("edited contract has unknown writer evidence", !edited.known());
    }

    @SuppressWarnings("unchecked")
    private void strictIndependenceLiveAndDryRun(Check check, Path sandbox, Path home) throws Exception {
        // Canonical alias match: planner vendor 'codex' vs plan_reviewer vendor 'openai'.
        writePlannerProfile(home, "plan-codex", "codex", "plan");
        Path counter = sandbox.resolve("strict-same-vendor.count");
        writePlanReviewerProfile(home, "rev-openai", "openai", "plan-review-pass", counter, 1);
        writePolicy(home, List.of("plan-codex"), List.of("rev-openai"), true, "stub-impl", "rev-code");

        Path projectDry = sandbox.resolve("strict-dry");
        scaffoldProject(projectDry);
        DoCommand.Outcome dry = new DoCommand(new ProcessRunner()).run(
                new DoCommand.Options(projectDry, GOAL, "app", "low", "hello", "prep-strict-dry",
                        "HEAD", true, true, false, false, false, true, null, "always"),
                UserConfig.load(home));
        check.that("strict dry-run blocks same canonical vendor", !dry.ok());
        check.eq("dry-run reports independent_review_unavailable",
                "independent_review_unavailable", dry.code());
        Map<String, Object> dryReview = (Map<String, Object>) dry.report().get("plan_review");
        Map<String, Object> dryRejected = (Map<String, Object>) dryReview.get("rejected_profiles");
        check.eq("dry-run records same_vendor_as_writer",
                "same_vendor_as_writer", dryRejected.get("rev-openai"));
        check.that("dry-run never executed reviewer process", !Files.exists(counter));

        Path projectLive = sandbox.resolve("strict-live");
        scaffoldProject(projectLive);
        DoCommand.Outcome live = new DoCommand(new ProcessRunner()).run(
                new DoCommand.Options(projectLive, GOAL, "app", "low", "hello", "prep-strict-live",
                        "HEAD", true, false, false, false, false, true, null, "always"),
                UserConfig.load(home));
        check.that("strict live blocks same canonical vendor", !live.ok());
        check.eq("live reports independent_review_unavailable",
                "independent_review_unavailable", live.code());
        check.that("live refused before dispatching plan_reviewer", !Files.exists(counter));
        check.eq("only planner call counted (refused reviewer not charged)",
                1L, live.report().get("preparation_role_runs"));
    }

    @SuppressWarnings("unchecked")
    private void permissiveSingleVendorCompatibility(Check check, Path sandbox, Path home) throws Exception {
        writePlannerProfile(home, "plan-openai", "openai", "plan");
        writePlanReviewerProfile(home, "rev-openai", "openai", "plan-review-pass",
                sandbox.resolve("permissive.count"), 1);
        writePolicy(home, List.of("plan-openai"), List.of("rev-openai"), false, "stub-impl", "rev-code");

        Path projectDry = sandbox.resolve("perm-dry");
        scaffoldProject(projectDry);
        DoCommand.Outcome dry = new DoCommand(new ProcessRunner()).run(
                new DoCommand.Options(projectDry, GOAL, "app", "low", "hello", "prep-perm-dry",
                        "HEAD", true, true, false, false, false, true, null, "always"),
                UserConfig.load(home));
        check.that("non-strict dry-run preserves single-vendor compatibility", dry.ok());
        Map<String, Object> dryReview = (Map<String, Object>) dry.report().get("plan_review");
        check.eq("non-strict dry-run honestly reports same_vendor_unverified",
                RoleResolver.SAME_VENDOR_UNVERIFIED, dryReview.get("assurance"));

        Path projectLive = sandbox.resolve("perm-live");
        scaffoldProject(projectLive);
        DoCommand.Outcome live = new DoCommand(new ProcessRunner()).run(
                new DoCommand.Options(projectLive, GOAL, "app", "low", "hello", "prep-perm-live",
                        "HEAD", true, false, false, false, false, true, null, "always"),
                UserConfig.load(home));
        check.that("non-strict live preserves single-vendor compatibility", live.ok());
        Map<String, Object> liveReview = (Map<String, Object>) live.report().get("plan_review");
        List<Map<String, Object>> history = (List<Map<String, Object>>) liveReview.get("history");
        check.eq("non-strict live records same_vendor_unverified, never independent",
                RoleResolver.SAME_VENDOR_UNVERIFIED, history.get(0).get("assurance"));
        Map<String, Object> reviewerReport = Json.parseObject(Files.readString(
                projectLive.resolve(".oseer/runs/prep-perm-live/role-plan_reviewer.json"),
                StandardCharsets.UTF_8));
        check.eq("role report records same_vendor_unverified",
                RoleResolver.SAME_VENDOR_UNVERIFIED, reviewerReport.get("independence"));
        check.eq("role report still records avoided_vendors",
                List.of("openai"), reviewerReport.get("avoided_vendors"));
    }

    @SuppressWarnings("unchecked")
    private void verdictConsistencyAndAmendmentRollback(Check check, Path sandbox, Path home) throws Exception {
        writePlannerProfile(home, "plan-openai", "openai", "plan");
        writePlannerProfile(home, "plan-amend-openai", "openai", "plan-amend");

        // Case 1: verdict "fail" with 0 P1 findings -> protocol violation before redraft.
        writePlanReviewerProfile(home, "rev-fail-no-p1", "google", "plan-review-fail-no-p1",
                sandbox.resolve("fail-no-p1.count"), 1);
        writePolicy(home, List.of("plan-openai"), List.of("rev-fail-no-p1"), true, "stub-impl", "rev-code");

        Path p1 = sandbox.resolve("contradiction-fail");
        scaffoldProject(p1);
        DoCommand.Outcome failNoP1 = new DoCommand(new ProcessRunner()).run(
                new DoCommand.Options(p1, GOAL, "app", "low", "hello", "prep-fail-no-p1",
                        "HEAD", true, false, false, false, false, true, null, "always"),
                UserConfig.load(home));
        check.that("fail with 0 P1 fails preparation", !failNoP1.ok());
        check.eq("fail with 0 P1 is protocol violation",
                "plan_reviewer_protocol_violation", failNoP1.code());
        check.eq("no redraft paid on fail with 0 P1", 2L, failNoP1.report().get("preparation_role_runs"));
        check.that("redraft context never created on fail with 0 P1",
                !Files.exists(p1.resolve(".oseer/runs/prep-fail-no-p1/context/prepare-redraft.md")));

        // Case 2: verdict "pass" with P1 finding -> protocol violation before redraft.
        writePlanReviewerProfile(home, "rev-pass-with-p1", "google", "plan-review-pass-with-p1",
                sandbox.resolve("pass-with-p1.count"), 1);
        writePolicy(home, List.of("plan-openai"), List.of("rev-pass-with-p1"), true, "stub-impl", "rev-code");

        Path p2 = sandbox.resolve("contradiction-pass");
        scaffoldProject(p2);
        DoCommand.Outcome passWithP1 = new DoCommand(new ProcessRunner()).run(
                new DoCommand.Options(p2, GOAL, "app", "low", "hello", "prep-pass-with-p1",
                        "HEAD", true, false, false, false, false, true, null, "always"),
                UserConfig.load(home));
        check.that("pass with P1 fails preparation", !passWithP1.ok());
        check.eq("pass with P1 is protocol violation",
                "plan_reviewer_protocol_violation", passWithP1.code());
        check.eq("no redraft paid on pass with P1", 2L, passWithP1.report().get("preparation_role_runs"));
        check.that("redraft context never created on pass with P1",
                !Files.exists(p2.resolve(".oseer/runs/prep-pass-with-p1/context/prepare-redraft.md")));

        // Case 3: amendment rollback + 0 extra paid calls on BOTH contradictions.
        for (String[] pair : new String[][] {
                {"amend-fail-no-p1", "rev-fail-no-p1"},
                {"amend-pass-with-p1", "rev-pass-with-p1"}}) {
            writePolicy(home, List.of("plan-amend-openai"), List.of(pair[1]), true, "stub-impl", "rev-code");
            Path project = sandbox.resolve(pair[0]);
            String inForce = setupAmendmentProject(project, "gap-1");
            Map<String, Object> summary = amendmentSummary("gap-1");
            ApproveEnv env = new ApproveEnv(System::currentTimeMillis, millis -> {},
                    (path, gate) -> { throw new IllegalStateException("no gate"); }, home);
            Map<String, Object> res = (Map<String, Object>) ContractAmendment.amendContract(
                    project, "gap-1", summary, new String[] {"--no-workspace-status", "--quiet"}, env)
                    .get("contract_amendment");
            check.eq(pair[0] + " does not go through", false, res.get("ok"));
            check.eq(pair[0] + " reports protocol violation",
                    "plan_reviewer_protocol_violation", res.get("code"));
            check.eq(pair[0] + " pays no redraft (2 calls: planner + reviewer)",
                    2L, ((Number) res.get("role_runs")).longValue());
            check.eq(pair[0] + " rolls back contract verbatim",
                    inForce, Files.readString(project.resolve(".oseer/tasks/hello.yaml"), StandardCharsets.UTF_8));
            check.eq(pair[0] + " leaves decision pending", HumanDecision.State.PENDING,
                    new ApprovalStore(project).read("gap-1").state());
        }
    }

    @SuppressWarnings("unchecked")
    private void amendmentInheritsPriorPlannerProvenance(Check check, Path sandbox, Path home) throws Exception {
        writePlannerProfile(home, "plan-amend-openai", "openai", "plan-amend");
        Path revCounter = sandbox.resolve("amend-prior-rev.count");
        writePlanReviewerProfile(home, "rev-google", "google", "plan-review-pass", revCounter, 1);
        writePolicy(home, List.of("plan-amend-openai"), List.of("rev-google"), true, "stub-impl", "rev-code");

        // Subcase A: prior run gap-1 had a planner from 'google'; amending planner is 'openai';
        // strict plan_reviewer 'google' must be refused because amended contract inherits 'google'.
        Path inherited = sandbox.resolve("amend-inherits-prior");
        String inForce = setupAmendmentProject(inherited, "gap-1");
        Files.writeString(inherited.resolve(".oseer/runs/gap-1/role-planner.json"),
                Json.write(Map.of("profile", "prior-google-plan", "vendor", "google")),
                StandardCharsets.UTF_8);
        ApproveEnv env = new ApproveEnv(System::currentTimeMillis, millis -> {},
                (path, gate) -> { throw new IllegalStateException("no gate"); }, home);
        Map<String, Object> res = (Map<String, Object>) ContractAmendment.amendContract(
                inherited, "gap-1", amendmentSummary("gap-1"),
                new String[] {"--no-workspace-status", "--quiet"}, env).get("contract_amendment");
        check.eq("amendment inheriting google author refuses google plan_reviewer", false, res.get("ok"));
        check.eq("reports independent_review_unavailable", "independent_review_unavailable", res.get("code"));
        check.that("refused google plan_reviewer never ran", !Files.exists(revCounter));
        check.eq("only amending planner counted", 1L, ((Number) res.get("role_runs")).longValue());
        check.eq("withdrawn amendment restores original contract",
                inForce, Files.readString(inherited.resolve(".oseer/tasks/hello.yaml"), StandardCharsets.UTF_8));

        // Subcase B: prior run gap-1 recorded preparation_role_runs=1 but has no role-planner.json
        // -> unknown prior provenance -> strict plan_reviewer refuses writer_provenance_unknown.
        Path unknownPrior = sandbox.resolve("amend-unknown-prior");
        String inForceUnknown = setupAmendmentProject(unknownPrior, "gap-1");
        Files.writeString(unknownPrior.resolve(".oseer/runs/gap-1/run.json"),
                Json.write(Map.of("prepare", "always", "preparation_role_runs", 1)),
                StandardCharsets.UTF_8);
        Map<String, Object> resUnknown = (Map<String, Object>) ContractAmendment.amendContract(
                unknownPrior, "gap-1", amendmentSummary("gap-1"),
                new String[] {"--no-workspace-status", "--quiet"}, env).get("contract_amendment");
        check.eq("unknown prior provenance fails strict plan_reviewer", false, resUnknown.get("ok"));
        check.eq("unknown prior provenance reports independent_review_unavailable",
                "independent_review_unavailable", resUnknown.get("code"));
        check.contains("message names writer_provenance_unknown",
                String.valueOf(resUnknown.get("message")), "writer_provenance_unknown");
        check.that("reviewer still never ran on unknown provenance", !Files.exists(revCounter));
        check.eq("contract withdrawn on unknown provenance",
                inForceUnknown, Files.readString(unknownPrior.resolve(".oseer/tasks/hello.yaml"), StandardCharsets.UTF_8));

        // Subcase C: the planner report lives on the draft run, not the decision run.
        Path crossRun = sandbox.resolve("amend-cross-run");
        String inForceCross = setupAmendmentProject(crossRun, "impl-1");
        Path draftRun = crossRun.resolve(".oseer/runs/draft-hello");
        Files.createDirectories(draftRun);
        Files.writeString(draftRun.resolve("run.json"),
                Json.write(Map.of("task_id", "hello", "preparation_role_runs", 1)), StandardCharsets.UTF_8);
        Files.writeString(draftRun.resolve("role-planner.json"),
                Json.write(Map.of("profile", "prior-anthropic-plan", "vendor", "anthropic")), StandardCharsets.UTF_8);
        Files.writeString(draftRun.resolve("role-planner.attempt-2.json"),
                Json.write(Map.of("profile", "prior-google-plan", "vendor", "google")), StandardCharsets.UTF_8);
        Map<String, Object> resCross = (Map<String, Object>) ContractAmendment.amendContract(
                crossRun, "impl-1", amendmentSummary("impl-1"),
                new String[] {"--no-workspace-status", "--quiet"}, env).get("contract_amendment");
        check.eq("planner redraft from another run blocks a same-vendor reviewer", false, resCross.get("ok"));
        check.eq("cross-run author reports independent_review_unavailable",
                "independent_review_unavailable", resCross.get("code"));
        check.eq("cross-run refusal restores the contract",
                inForceCross, Files.readString(crossRun.resolve(".oseer/tasks/hello.yaml"), StandardCharsets.UTF_8));
    }

    @SuppressWarnings("unchecked")
    private void runOverrideThroughPreparationAndLoop(Check check, Path sandbox, Path home) throws Exception {
        writePlannerProfile(home, "plan-default", "openai", "plan");
        writePlannerProfile(home, "plan-alt", "anthropic", "plan");
        writePlanReviewerProfile(home, "rev-default", "google", "plan-review-pass",
                sandbox.resolve("ov-rev-default.count"), 1);
        writePlanReviewerProfile(home, "rev-alt", "deepseek", "plan-review-pass",
                sandbox.resolve("ov-rev-alt.count"), 1);
        writePlanReviewerProfile(home, "rev-same-anthropic", "anthropic", "plan-review-pass",
                sandbox.resolve("ov-rev-same.count"), 1);
        writeImplementerProfile(home, "stub-impl", "openai");
        writeCodeReviewerProfile(home, "rev-code", "google");
        writePolicy(home, List.of("plan-default", "plan-alt"),
                List.of("rev-default", "rev-alt", "rev-same-anthropic"),
                true, "stub-impl", "rev-code");

        RunOverride bootstrapOverride = RunOverride.fromArgs(new String[] {
                "--use", "prepare=plan-alt",
                "--use", "plan-review=rev-alt"
        });

        // 1. Readiness spy + --draft-only honors --use prepare & --use plan-review.
        Path draftProj = sandbox.resolve("override-draft");
        scaffoldProject(draftProj);
        Set<String> checkedProfiles = new LinkedHashSet<>();
        DoCommand.Outcome drafted = new DoCommand(new ProcessRunner())
                .withOverride(bootstrapOverride)
                .withReadiness((user, project, profiles, strictCost, progress) -> {
                    for (Profile p : profiles) checkedProfiles.add(p.name());
                    return Map.of("ok", true, "code", "ok", "results", List.of());
                })
                .run(new DoCommand.Options(draftProj, GOAL, "app", "low", "hello", "ov-draft",
                        "HEAD", true, false, false, false, false, true, null, "always"),
                        UserConfig.load(home));
        check.that("override --draft-only succeeds", drafted.ok());
        check.that("readiness checked pinned prepare profile", checkedProfiles.contains("plan-alt"));
        check.that("readiness checked pinned plan-review profile", checkedProfiles.contains("rev-alt"));
        Map<String, Object> draftReview = (Map<String, Object>) drafted.report().get("plan_review");
        List<Map<String, Object>> draftHistory = (List<Map<String, Object>>) draftReview.get("history");
        check.eq("override pinned planner ran", "plan-alt", draftHistory.get(0).get("planner_profile"));
        check.eq("override pinned plan_reviewer ran", "rev-alt", draftHistory.get(0).get("reviewer_profile"));

        // 2. --dry-run honors --use prepare & --use plan-review.
        Path dryProj = sandbox.resolve("override-dry");
        scaffoldProject(dryProj);
        DoCommand.Outcome dry = new DoCommand(new ProcessRunner())
                .withOverride(bootstrapOverride)
                .run(new DoCommand.Options(dryProj, GOAL, "app", "low", "hello", "ov-dry",
                        "HEAD", true, true, false, false, false, false, null, "always"),
                        UserConfig.load(home));
        check.that("override --dry-run succeeds", dry.ok());
        Map<String, Object> dryReview = (Map<String, Object>) dry.report().get("plan_review");
        check.eq("dry-run previewed pinned planner", "plan-alt", dryReview.get("planner_profile"));
        check.eq("dry-run previewed pinned plan_reviewer", "rev-alt", dryReview.get("reviewer_profile"));
        check.eq("dry-run previewed independent assurance", RoleResolver.INDEPENDENT, dryReview.get("assurance"));
        List<Map<String, Object>> dryCast = (List<Map<String, Object>>) dry.report().get("cast");
        check.that("the do dry-run cast names the pinned planner", dryCast.stream().anyMatch(row ->
                "prepare".equals(row.get("stage")) && "plan-alt".equals(row.get("profile"))));
        check.that("and the pinned plan reviewer", dryCast.stream().anyMatch(row ->
                "plan-review".equals(row.get("stage")) && "rev-alt".equals(row.get("profile"))));

        // 3. Full `oseer do --prepare always` (Preparation + TaskLoop + WorkflowAdmission.overlayGap)
        // must accept prepare and plan-review overrides without throwing run_override_unknown_stage.
        Path fullProj = sandbox.resolve("override-full");
        scaffoldProject(fullProj);
        DoCommand.Outcome full = new DoCommand(new ProcessRunner())
                .withOverride(bootstrapOverride)
                .run(new DoCommand.Options(fullProj, GOAL, "app", "low", "hello", "ov-full",
                        "HEAD", true, false, false, false, false, false, null, "always"),
                        UserConfig.load(home));
        check.that("full oseer do with prepare and plan-review overrides succeeds through TaskLoop", full.ok());
        Map<String, Object> fullReview = (Map<String, Object>) full.report().get("plan_review");
        List<Map<String, Object>> fullHistory = (List<Map<String, Object>>) fullReview.get("history");
        check.eq("full run used pinned planner", "plan-alt", fullHistory.get(0).get("planner_profile"));
        check.eq("full run used pinned plan_reviewer", "rev-alt", fullHistory.get(0).get("reviewer_profile"));
        check.that("full run actually executed implementer and created output",
                Files.isRegularFile(fullProj.resolve("src/result.txt")));
        DoCommand.Outcome reused = new DoCommand(new ProcessRunner())
                .withOverride(bootstrapOverride)
                .run(new DoCommand.Options(fullProj, GOAL, "app", "low", "hello", "ov-reuse",
                        "HEAD", true, true, false, false, false, false, null, "auto"),
                        UserConfig.load(home));
        check.that("reusing the contract still previews", reused.ok());
        check.that("a reused contract admits the prepare pin",
                !"run_override_invalid".equals(reused.code()));
        List<Map<String, Object>> skipped = (List<Map<String, Object>>) reused.report().get("skipped_stages");
        check.that("prepare is reported skipped because the contract was reused", skipped.stream().anyMatch(row ->
                "prepare".equals(row.get("stage")) && "contract_reused".equals(row.get("reason"))));
        check.that("and plan-review is skipped with it", skipped.stream().anyMatch(row ->
                "plan-review".equals(row.get("stage")) && "contract_reused".equals(row.get("reason"))));

        DoCommand.Outcome alwaysExisting = new DoCommand(new ProcessRunner())
                .withOverride(bootstrapOverride)
                .run(new DoCommand.Options(fullProj, GOAL, "app", "low", "hello", "ov-always-existing",
                        "HEAD", true, true, false, false, false, false, null, "always"),
                        UserConfig.load(home));
        check.that("prepare always dry-run on an existing contract succeeds", alwaysExisting.ok());
        List<Map<String, Object>> alwaysCast =
                (List<Map<String, Object>>) alwaysExisting.report().get("cast");
        check.that("and the cast still names prepare", alwaysCast.stream().anyMatch(row ->
                "prepare".equals(row.get("stage")) && "plan-alt".equals(row.get("profile"))));
        check.that("and plan-review", alwaysCast.stream().anyMatch(row ->
                "plan-review".equals(row.get("stage")) && "rev-alt".equals(row.get("profile"))));

        // M4: --prepare always --draft-only --dry-run on an existing contract preserves the
        // preparation cast (prepare and plan-review) through finishDraftOnly.
        DoCommand.Outcome alwaysDraftDry = new DoCommand(new ProcessRunner())
                .withOverride(bootstrapOverride)
                .run(new DoCommand.Options(fullProj, GOAL, "app", "low", "hello", "ov-always-draft-dry",
                        "HEAD", true, true, false, false, false, true, null, "always"),
                        UserConfig.load(home));
        check.that("prepare always --draft-only --dry-run on existing contract succeeds", alwaysDraftDry.ok());
        List<Map<String, Object>> draftDryCast =
                (List<Map<String, Object>>) alwaysDraftDry.report().get("cast");
        check.that("draft-only dry-run keeps prepare in cast", draftDryCast != null && draftDryCast.stream().anyMatch(row ->
                "prepare".equals(row.get("stage")) && "plan-alt".equals(row.get("profile"))));
        check.that("draft-only dry-run keeps plan-review in cast", draftDryCast != null && draftDryCast.stream().anyMatch(row ->
                "plan-review".equals(row.get("stage")) && "rev-alt".equals(row.get("profile"))));

        // Live --prepare auto reuse with bootstrap overrides also succeeds (not only dryRun=true).
        DoCommand.Outcome liveReuse = new DoCommand(new ProcessRunner())
                .withOverride(bootstrapOverride)
                .run(new DoCommand.Options(fullProj, GOAL, "app", "low", "hello", "ov-reuse-live",
                        "HEAD", true, false, false, false, false, false, null, "auto"),
                        UserConfig.load(home));
        check.that("live auto reuse admits bootstrap overrides",
                !"run_override_invalid".equals(liveReuse.code()));

        // Live 2026-12-12: a retry of a run whose Plan and Plan review were pinned on the board
        // carried those pins into a continuation that does not plan, and stopped as
        // run_override_invalid before any role ran.
        TaskLoop.Outcome retried = new TaskLoop(new ProcessRunner())
                .run(new ConfigLoader().load(fullProj, "hello"), UserConfig.load(home), "ov-full-retry", false,
                        Map.of(), new TaskLoop.Continuation("ov-full", null, true));
        check.that("a continuation of a run with planning pins is not refused for them: " + retried.reason()
                        + " " + retried.summaryReport().get("message"),
                !"run_override_invalid".equals(retried.reason()));
        check.eq("and a refused overlay is no verdict on the work, so earlier verdicts stand", false,
                TaskLoop.isAboutTheWork("run_override_invalid"));

        // 4. Operator pin cannot waive strict independence.
        Path samePinProj = sandbox.resolve("override-same-pin");
        scaffoldProject(samePinProj);
        RunOverride sameVendorPin = RunOverride.fromArgs(new String[] {
                "--use", "prepare=plan-alt",
                "--use", "plan-review=rev-same-anthropic"
        });
        DoCommand.Outcome waived = new DoCommand(new ProcessRunner())
                .withOverride(sameVendorPin)
                .run(new DoCommand.Options(samePinProj, GOAL, "app", "low", "hello", "ov-same",
                        "HEAD", true, true, false, false, false, true, null, "always"),
                        UserConfig.load(home));
        check.that("pinned same-vendor plan_reviewer is still blocked under strict policy", !waived.ok());
        check.eq("reports independent_review_unavailable", "independent_review_unavailable", waived.code());

        // 5. Unknown stage in override is refused BEFORE readiness or planner dispatch.
        Path bogusProj = sandbox.resolve("override-bogus");
        scaffoldProject(bogusProj);
        boolean[] readinessCalled = {false};
        DoCommand.Outcome bogus = new DoCommand(new ProcessRunner())
                .withOverride(RunOverride.fromArgs(new String[] {"--use", "typo-stage=plan-alt"}))
                .withReadiness((user, project, profiles, strictCost, progress) -> {
                    readinessCalled[0] = true;
                    return Map.of("ok", true, "code", "ok", "results", List.of());
                })
                .run(new DoCommand.Options(bogusProj, GOAL, "app", "low", "hello", "ov-bogus",
                        "HEAD", true, false, false, false, false, true, null, "always"),
                        UserConfig.load(home));
        check.that("unknown override stage fails preparation", !bogus.ok());
        check.eq("unknown override stage code is run_override_invalid",
                "run_override_invalid", bogus.code());
        check.that("unknown override stage stops before readiness probes", !readinessCalled[0]);

        // 6. When --prepare off, TaskLoop / WorkflowAdmission STILL rejects 'prepare' as unknown.
        Path prepOffProj = sandbox.resolve("override-prep-off");
        scaffoldProject(prepOffProj);
        DoCommand.Outcome prepOff = new DoCommand(new ProcessRunner())
                .withOverride(RunOverride.fromArgs(new String[] {"--use", "prepare=plan-alt"}))
                .run(new DoCommand.Options(prepOffProj, GOAL, "app", "low", "hello", "ov-off",
                        "HEAD", true, false, false, false, false, false, null, "off"),
                        UserConfig.load(home));
        check.that("--prepare off refuses --use prepare=...", !prepOff.ok());
        check.eq("--prepare off reports run_override_invalid", "run_override_invalid", prepOff.code());

        Path autoSkip = sandbox.resolve("override-auto-skip");
        setupAmendmentProject(autoSkip, "unused-decision");
        DoCommand.Outcome skippedPin = new DoCommand(new ProcessRunner())
                .withOverride(RunOverride.fromArgs(new String[] {"--use", "prepare=plan-alt"}))
                .run(new DoCommand.Options(autoSkip, GOAL, "app", "low", "hello", "ov-auto-skip",
                        "HEAD", true, true, false, false, false, false, null, "auto"),
                        UserConfig.load(home));
        check.that("a skipped auto prepare admits --use prepare",
                !"run_override_invalid".equals(skippedPin.code()));

        Files.writeString(home.resolve("policy.yaml"), """
                version: 1
                roles:
                  implementer:
                    profiles: [stub-impl]
                    strategy: first
                    require_independent_vendor: false
                  reviewer:
                    profiles: [rev-code]
                    strategy: first
                    require_independent_vendor: true
                review:
                  required_for_risk: [medium, high]
                """);
        Path fresh = sandbox.resolve("auto-no-planner");
        scaffoldProject(fresh);
        DoCommand.Outcome draftedNew = new DoCommand(new ProcessRunner())
                .run(new DoCommand.Options(fresh, GOAL, "app", "low", "hello", "ov-no-planner",
                        "HEAD", true, true, false, false, false, false, null, "auto"),
                        UserConfig.load(home));
        check.that("auto with no planner still previews a new contract", draftedNew.ok());
        check.eq("and the contract was drafted, not reused", false, draftedNew.report().get("task_existed"));
        Object freshSkipped = draftedNew.report().get("skipped_stages");
        boolean claimedReuse = freshSkipped instanceof List<?> rows && rows.stream().anyMatch(row ->
                row instanceof Map<?, ?> map && "contract_reused".equals(map.get("reason")));
        check.that("a newly drafted contract is not labelled contract_reused", !claimedReuse);
        boolean markedNoPlanner = freshSkipped instanceof List<?> rows && rows.stream().anyMatch(row ->
                row instanceof Map<?, ?> map && "prepare".equals(map.get("stage"))
                        && "planner_not_configured".equals(map.get("reason")));
        check.that("fresh auto without planner marks prepare skipped as planner_not_configured", markedNoPlanner);

        // M4: --prepare auto --use prepare=... with no planner configured is consistent in Preview and Start.
        Path freshWithPin = sandbox.resolve("auto-no-planner-pin");
        scaffoldProject(freshWithPin);
        DoCommand.Outcome freshPinDry = new DoCommand(new ProcessRunner())
                .withOverride(RunOverride.fromArgs(new String[] {"--use", "prepare=plan-alt"}))
                .run(new DoCommand.Options(freshWithPin, GOAL, "app", "low", "hello", "ov-no-planner-pin-dry",
                        "HEAD", true, true, false, false, false, false, null, "auto"),
                        UserConfig.load(home));
        check.that("auto no-planner preview admits --use prepare", freshPinDry.ok());
        List<Map<String, Object>> pinDrySkipped =
                (List<Map<String, Object>>) freshPinDry.report().get("skipped_stages");
        check.that("auto no-planner preview marks prepare skipped",
                pinDrySkipped != null && pinDrySkipped.stream().anyMatch(row ->
                        "prepare".equals(row.get("stage")) && "planner_not_configured".equals(row.get("reason"))));
        DoCommand.Outcome freshPinLive = new DoCommand(new ProcessRunner())
                .withOverride(RunOverride.fromArgs(new String[] {"--use", "prepare=plan-alt"}))
                .run(new DoCommand.Options(freshWithPin, GOAL, "app", "low", "hello", "ov-no-planner-pin-live",
                        "HEAD", true, false, false, false, false, false, null, "auto"),
                        UserConfig.load(home));
        check.that("auto no-planner live start also admits --use prepare",
                !"run_override_invalid".equals(freshPinLive.code()));

        // B2: generic-vendor planners (saved model or gateway alias) resolve developer from
        // recorded vendor_attempts and never credit a strict plan_reviewer as independent.
        writePlannerProfile(home, "plan-local", "local", "plan");
        Path planLocalYaml = home.resolve("profiles/plan-local.yaml");
        String baseLocalPlanner = Files.readString(planLocalYaml).replace(
                "\"--prompt-file\", \"{{prompt_file}}\"",
                "\"--prompt-file\", \"{{prompt_file}}\", \"--model\", \"{{model}}\"");
        Files.writeString(planLocalYaml, baseLocalPlanner + "model: anthropic/claude-opus-4-6\n");
        writePlanReviewerProfile(home, "rev-anthropic-strict", "anthropic", "plan-review-pass",
                sandbox.resolve("local-plan-rev.count"), 1);
        writePolicy(home, List.of("plan-local"), List.of("rev-anthropic-strict"), true, "stub-impl", "rev-code");

        Path localPlanOverrideProj = sandbox.resolve("local-planner-anthropic");
        scaffoldProject(localPlanOverrideProj);
        DoCommand.Outcome localPlanSameDev = new DoCommand(new ProcessRunner())
                .run(new DoCommand.Options(localPlanOverrideProj, GOAL, "app", "low", "hello", "ov-local-plan-anth",
                        "HEAD", true, false, false, false, false, true, null, "always"),
                        UserConfig.load(home));
        check.that("generic planner running anthropic model refuses strict anthropic plan_reviewer",
                !localPlanSameDev.ok());
        check.eq("reports independent_review_unavailable", "independent_review_unavailable",
                localPlanSameDev.code());

        Files.writeString(planLocalYaml, baseLocalPlanner + "model: gateway-alias\n");
        Path localPlanAliasProj = sandbox.resolve("local-planner-alias");
        scaffoldProject(localPlanAliasProj);
        DoCommand.Outcome localPlanAlias = new DoCommand(new ProcessRunner())
                .run(new DoCommand.Options(localPlanAliasProj, GOAL, "app", "low", "hello", "ov-local-plan-alias",
                        "HEAD", true, false, false, false, false, true, null, "always"),
                        UserConfig.load(home));
        check.that("generic planner with gateway alias refuses strict anthropic plan_reviewer",
                !localPlanAlias.ok());
        check.eq("gateway alias planner reports independent_review_unavailable",
                "independent_review_unavailable", localPlanAlias.code());
    }

    private String setupAmendmentProject(Path project, String runId) throws Exception {
        scaffoldProject(project);
        String inForce = """
                version: 1
                id: hello
                goal: "%s"
                risk: low
                scope: app
                checks: fast
                visual_qa:
                  required: true
                  start: "python -m http.server 4173 --bind 127.0.0.1"
                  url: "http://127.0.0.1:4173/"
                  scenarios:
                    - "1280x720: testid=greeting visible"
                """.formatted(GOAL);
        Files.writeString(project.resolve(".oseer/tasks/hello.yaml"), inForce, StandardCharsets.UTF_8);
        Path summaryFile = project.resolve(".oseer/runs").resolve(runId).resolve("task-run.json");
        Files.createDirectories(summaryFile.getParent());
        Files.writeString(summaryFile, Json.write(amendmentSummary(runId)), StandardCharsets.UTF_8);
        new ApprovalStore(project).createFailure(runId, "hello", TaskLoop.CONTRACT_AMENDMENT, summaryFile, null);
        return inForce;
    }

    private static Map<String, Object> amendmentSummary(String runId) {
        return new LinkedHashMap<>(Map.of(
                "run_id", runId,
                "task_id", "hello",
                "reason", TaskLoop.CONTRACT_AMENDMENT,
                "decision_kind", "failure",
                "finding_history", List.of(Map.of("stage", "review", "attempt", 0, "findings", List.of(
                        Map.of("id", "GAP-1", "severity", "P3", "category", "contract_gap", "status", "open",
                                "message", "the acceptance never checks the text"))))));
    }

    private void scaffoldProject(Path project) throws Exception {
        Files.createDirectories(project.resolve(".oseer/tasks"));
        Files.createDirectories(project.resolve("src"));
        String existsCheck = WINDOWS
                ? "if exist src\\\\result.txt (exit /b 0) else (exit /b 1)"
                : "test -f src/result.txt";
        Files.writeString(project.resolve(".oseer/project.yaml"), """
                version: 1
                project: demo
                base_ref: HEAD
                checks:
                  fast: ["%s"]
                scopes:
                  app: ["src"]
                defaults:
                  checks: fast
                  risk: medium
                """.formatted(existsCheck));
        Files.writeString(project.resolve("src/seed.txt"), "seed\n");
        git(project, "init", "-q", "-b", "main", ".");
        git(project, "config", "user.email", "test@example.invalid");
        git(project, "config", "user.name", "test");
        git(project, "add", "-A");
        git(project, "commit", "-qm", "base");
    }

    private void writePolicy(Path home, List<String> planners, List<String> planReviewers,
                             boolean strictPlanReview, String implementer, String reviewer)
            throws IOException {
        Files.writeString(home.resolve("policy.yaml"), """
                version: 1
                roles:
                  planner:
                    profiles: [%s]
                    strategy: first
                    require_independent_vendor: false
                  plan_reviewer:
                    profiles: [%s]
                    strategy: first
                    require_independent_vendor: %s
                  implementer:
                    profiles: [%s]
                    strategy: first
                    require_independent_vendor: false
                  reviewer:
                    profiles: [%s]
                    strategy: first
                    require_independent_vendor: true
                review:
                  required_for_risk: [medium, high]
                """.formatted(String.join(", ", planners), String.join(", ", planReviewers),
                strictPlanReview, implementer, reviewer));
    }

    private void writePlannerProfile(Path home, String name, String vendor, String stubMode)
            throws IOException {
        Files.writeString(home.resolve("profiles/" + name + ".yaml"), """
                version: 1
                profile: %s
                role: planner
                vendor: %s
                command: %s
                read_only: true
                args: ["-cp", %s, "dev.oseer.testing.StubVendor", "%s", "--prompt-file", "{{prompt_file}}"]
                limits: { wall_clock_minutes: 2 }
                prompt_template: prompts/planner.md
                json_schema: schemas/planner.json
                artifact:
                  required_fields: [role, task_id, status, operator_goal, task_kind, deliverable, non_goals, subtasks, acceptance, target, required_access, risk, estimate, stop_conditions, scope]
                verification:
                  verified_on: "2026-09-10"
                """.formatted(name, vendor, yaml(javaExecutable()), yaml(absoluteClassPath()), stubMode));
    }

    private void writePlanReviewerProfile(Path home, String name, String vendor, String stubMode,
                                          Path counter, int threshold) throws IOException {
        Files.deleteIfExists(counter);
        Files.writeString(home.resolve("profiles/" + name + ".yaml"), """
                version: 1
                profile: %s
                role: plan_reviewer
                vendor: %s
                command: %s
                read_only: true
                args: ["-cp", %s, "dev.oseer.testing.StubVendor", "%s", "--counter", %s, "--threshold", "%d", "--prompt-file", "{{prompt_file}}"]
                limits: { wall_clock_minutes: 2 }
                prompt_template: prompts/plan-reviewer.md
                json_schema: schemas/plan-reviewer.json
                artifact:
                  required_fields: [role, task_id, status, verdict, summary, findings]
                verification:
                  verified_on: "2026-09-18"
                """.formatted(name, vendor, yaml(javaExecutable()), yaml(absoluteClassPath()), stubMode,
                yaml(counter.toString()), threshold));
    }

    private void writeImplementerProfile(Path home, String name, String vendor) throws IOException {
        Files.writeString(home.resolve("profiles/" + name + ".yaml"), """
                version: 1
                profile: %s
                role: implementer
                vendor: %s
                command: %s
                read_only: false
                args: ["-cp", %s, "dev.oseer.testing.StubVendor", "impl", "--prompt-file", "{{prompt_file}}"]
                limits: { wall_clock_minutes: 2 }
                prompt_template: prompts/implementer.md
                json_schema: schemas/implementer.json
                artifact:
                  required_fields: [role, task_id, status, summary, files_changed]
                verification:
                  verified_on: "2026-09-10"
                """.formatted(name, vendor, yaml(javaExecutable()), yaml(absoluteClassPath())));
    }

    private void writeCodeReviewerProfile(Path home, String name, String vendor) throws IOException {
        Files.writeString(home.resolve("profiles/" + name + ".yaml"), """
                version: 1
                profile: %s
                role: reviewer
                vendor: %s
                command: %s
                read_only: true
                args: ["-cp", %s, "dev.oseer.testing.StubVendor", "review", "--prompt-file", "{{prompt_file}}"]
                limits: { wall_clock_minutes: 2 }
                prompt_template: prompts/reviewer.md
                json_schema: schemas/reviewer.json
                artifact:
                  required_fields: [role, task_id, status, verdict, summary, findings]
                verification:
                  verified_on: "2026-09-10"
                """.formatted(name, vendor, yaml(javaExecutable()), yaml(absoluteClassPath())));
    }

    private static String yaml(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static String absoluteClassPath() {
        String separator = java.io.File.pathSeparator;
        String[] entries = System.getProperty("java.class.path")
                .split(java.util.regex.Pattern.quote(separator));
        StringBuilder builder = new StringBuilder();
        for (String entry : entries) {
            if (entry.isBlank()) continue;
            if (builder.length() > 0) builder.append(separator);
            builder.append(Path.of(entry).toAbsolutePath().normalize());
        }
        return builder.toString();
    }

    private static String javaExecutable() {
        return Path.of(System.getProperty("java.home"), "bin", WINDOWS ? "java.exe" : "java").toString();
    }

    private static void git(Path cwd, String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));
        ProcessRunner.Result result = new ProcessRunner().run(command, cwd, Duration.ofSeconds(30));
        if (!result.ok()) {
            throw new IllegalStateException("git " + String.join(" ", args) + ": " + result.stderr());
        }
    }

    private static void deleteTree(Path root) throws Exception {
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                if (WINDOWS) {
                    try { Files.setAttribute(path, "dos:readonly", false); } catch (Exception ignored) {}
                }
                try { Files.deleteIfExists(path); } catch (Exception ignored) {}
            }
        }
    }
}
