package dev.oseer.run;

import dev.oseer.config.ConfigException;
import dev.oseer.config.ConfigLoader;
import dev.oseer.config.ModelDeveloper;
import dev.oseer.config.PlannerDraft;
import dev.oseer.config.Profile;
import dev.oseer.config.ProjectConfig;
import dev.oseer.config.RunOverride;
import dev.oseer.config.TaskDraft;
import dev.oseer.config.TaskSpec;
import dev.oseer.config.UserConfig;
import dev.oseer.config.UserSetup;
import dev.oseer.config.Workflow;
import dev.oseer.core.OseerLog;
import dev.oseer.execution.WorktreeLease;
import dev.oseer.git.GitRepository;
import dev.oseer.json.Json;
import dev.oseer.json.Schema;
import dev.oseer.ledger.EvidenceLedger;
import dev.oseer.ledger.HomeCorpus;
import dev.oseer.process.ProcessRunner;
import dev.oseer.role.RoleResolver;
import dev.oseer.role.RoleRunner;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The planner's place in {@code oseer do}: one read-only call, bounded by the profile and
 * by Overseer, whose draft is compiled rather than trusted, optionally reviewed by a second
 * planner ({@code plan_reviewer}).
 *
 * <p>Delegates context generation to {@link PreparationContextBuilder} and accounting/review
 * summaries to {@link PlanReviewCoordinator}.
 */
public final class Preparation {

    private static final OseerLog LOG = OseerLog.of(Preparation.class);

    public static final Set<String> MODES = Set.of("off", "auto", "always");
    public static final String STAGE_PREPARE = "prepare";
    public static final String STAGE_PLAN_REVIEW = "plan-review";
    public static final Set<String> BOOTSTRAP_STAGES = Set.of(STAGE_PREPARE, STAGE_PLAN_REVIEW);
    public static final String PROTOCOL = "planner_protocol_violation";
    public static final String DRAFT_INVALID = "planner_draft_invalid";
    public static final String REVIEW_REMAINS = "plan_review_findings_remain";
    public static final String AMENDMENT_EMPTY = "contract_amendment_empty";

    private static final int PROTOCOL_RETRIES = 1;
    private static final int REDRAFTS = 1;

    public record Outcome(
            boolean ok,
            String code,
            String message,
            RoleRunner.Outcome role,
            TaskDraft.Written written,
            int roleRuns,
            double costUsd,
            int unpriced,
            Map<String, Object> planReview,
            List<Map<String, Object>> calls,
            long tokens,
            int unmetered) {

        public Outcome(boolean ok, String code, String message, RoleRunner.Outcome role,
                       TaskDraft.Written written, int roleRuns, double costUsd, int unpriced,
                       Map<String, Object> planReview, List<Map<String, Object>> calls) {
            this(ok, code, message, role, written, roleRuns, costUsd, unpriced, planReview, calls, 0, 0);
        }

        public Outcome(boolean ok, String code, String message, RoleRunner.Outcome role,
                       TaskDraft.Written written, int roleRuns, double costUsd, int unpriced,
                       Map<String, Object> planReview) {
            this(ok, code, message, role, written, roleRuns, costUsd, unpriced, planReview, List.of());
        }

        public Outcome(boolean ok, String code, String message, RoleRunner.Outcome role,
                       TaskDraft.Written written, int roleRuns, double costUsd, int unpriced) {
            this(ok, code, message, role, written, roleRuns, costUsd, unpriced, null, List.of());
        }
    }

    public record Amendment(String before, List<Map<String, Object>> gaps, RoleResolver.Writers priorWriters) {
        public Amendment(String before, List<Map<String, Object>> gaps) {
            this(before, gaps, RoleResolver.Writers.NONE);
        }
    }

    public record PlannerLimits(TaskSpec.Budget budget, long timeoutMinutes) {}

    /**
     * @param tokens    input plus output tokens the calls reported
     * @param unmetered calls that reported neither a price nor a token count, so a token
     *                  ceiling cannot be said to have bound them
     */
    record Spend(int runs, double cost, int unpriced, long tokens, int unmetered) {
        Spend(int runs, double cost, int unpriced) {
            this(runs, cost, unpriced, 0, 0);
        }

        Spend plus(Spend other) {
            return new Spend(runs + other.runs, cost + other.cost, unpriced + other.unpriced,
                    tokens + other.tokens, unmetered + other.unmetered);
        }
    }

    private final ProcessRunner processes;
    private final Progress progress;
    private Amendment amendment;
    private String amendedText;
    private RoleRunner.DispatchGate chain = () -> {};
    private Workspace workspace = Workspace.NONE;
    private RunOverride override = RunOverride.NONE;
    private String draftMode;
    private Long draftRoleRuns;
    private Double draftCostUsd;
    private final List<Map<String, Object>> calls = new ArrayList<>();

    public Preparation(ProcessRunner processes, Progress progress) {
        this.processes = processes;
        this.progress = progress == null ? Progress.SILENT : progress;
    }

    public Preparation withDraftOptions(String mode, Long maxRoleRuns, Double maxCostUsd) {
        this.draftMode = mode;
        this.draftRoleRuns = maxRoleRuns;
        this.draftCostUsd = maxCostUsd;
        return this;
    }

    public Preparation withWorkspace(Workspace workspace) {
        this.workspace = workspace == null ? Workspace.NONE : Workspace.guarded(workspace);
        return this;
    }

    public Preparation withOverride(RunOverride override) {
        this.override = override == null ? RunOverride.NONE : override;
        return this;
    }

    public Preparation amending(Amendment amendment) {
        this.amendment = amendment;
        return this;
    }

    public Preparation within(RoleRunner.DispatchGate chain) {
        this.chain = chain;
        return this;
    }

    public static String parseMode(String raw) {
        if (raw == null || raw.isBlank()) return "off";
        String mode = raw.strip().toLowerCase(Locale.ROOT);
        if (!MODES.contains(mode)) {
            throw new IllegalArgumentException("--prepare must be off, auto or always; got '" + raw + "'");
        }
        return mode;
    }

    public static boolean shouldDispatch(String mode, boolean contractExists) {
        if ("always".equals(mode)) return true;
        if ("auto".equals(mode)) return !contractExists;
        return false;
    }

    public static boolean reviewsPlans(UserConfig user) {
        return user != null && user.policy() != null && user.policy().roles().containsKey("plan_reviewer");
    }

    public static List<String> payingStages(UserConfig user) {
        return reviewsPlans(user) ? List.of("planner", "plan-review") : List.of("planner");
    }

    public static List<String> payingRoles(UserConfig user) {
        return reviewsPlans(user) ? List.of("planner", "plan_reviewer") : List.of("planner");
    }

    public static Set<String> bootstrapStagesFor(UserConfig user, TaskLoop.Preparation prior) {
        // A reused contract and a skipped auto prepare still accept prepare and plan-review
        // overrides. Preview and the live loop otherwise disagree: one shows the pin, the
        // other refuses it as an unknown stage. Prepare off never reserved that work.
        if (prior == null) return Set.of();
        boolean admitted = prior.includedInPlan() || prior.roleRuns() > 0
                || ("auto".equals(prior.mode()) && prior.runReserved());
        if (!admitted) return Set.of();
        return reviewsPlans(user) ? BOOTSTRAP_STAGES : Set.of(STAGE_PREPARE);
    }

    static String overlayProblem(Path root, UserConfig user, RoleRunner roles, RunOverride override) {
        if (override == null || override.isEmpty()) return null;
        Set<String> known = new LinkedHashSet<>();
        Set<String> nonRole = new LinkedHashSet<>();
        known.add(STAGE_PREPARE);
        if (reviewsPlans(user)) known.add(STAGE_PLAN_REVIEW);
        if (user != null && user.policy() != null && user.policy().workflow() != null) {
            for (Workflow.Stage stage : user.policy().workflow().stages()) {
                if (stage.kind() == Workflow.Kind.ROLE) known.add(stage.name());
                else nonRole.add(stage.name());
            }
        }
        for (String stage : override.stages()) {
            if (known.contains(stage)) continue;
            if (nonRole.contains(stage)) {
                return "stage '" + stage + "' is not a role stage, so --use, --effort and --host have nothing to "
                        + "change there. The stages an overlay can change are " + known + "; nothing was dispatched.";
            }
            if (STAGE_PLAN_REVIEW.equals(stage) && !reviewsPlans(user)) {
                return "stage 'plan-review' is not configured (role 'plan_reviewer' is absent from policy.yaml), "
                        + "so the overlay naming it would do nothing.";
            }
            return "no stage called '" + stage + "' in preparation or this workflow, so the overlay naming it "
                    + "would do nothing. Known stages: " + known;
        }
        for (String[] pair : new String[][] {{STAGE_PREPARE, "planner"}, {STAGE_PLAN_REVIEW, "plan_reviewer"}}) {
            String stage = pair[0];
            String role = pair[1];
            if (!override.stages().contains(stage)) continue;
            if (STAGE_PLAN_REVIEW.equals(stage) && !reviewsPlans(user)) continue;
            Profile chosen = roles.peek(root, user, stage, role, RoleResolver.Writers.NONE, 0);
            if (chosen == null) continue;
            String problem = override.problem(stage, chosen, user.profiles(), user);
            if (problem != null) return problem;
        }
        return null;
    }

    public static int mostAmendmentCalls(UserConfig user) {
        return 1 + PROTOCOL_RETRIES + REDRAFTS + (reviewsPlans(user) ? 1 + REDRAFTS : 0);
    }

    public static TaskLoop.Preparation recordSkipped(Path root, String runId, String taskId, String mode)
            throws IOException {
        return recordSkipped(root, runId, taskId, mode, null);
    }

    public static TaskLoop.Preparation recordSkipped(Path root, String runId, String taskId,
                                                     String mode, Path home) throws IOException {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("prepare", mode);
        EvidenceLedger ledger = new EvidenceLedger(root, runId, home);
        ledger.reserveWorkflowRun(taskId, extra);
        ledger.markPrepared(0, 0, 0);
        return new TaskLoop.Preparation(mode, true, 0, 0, 0, false);
    }

    public Outcome run(Path root, ProjectConfig project, UserConfig user, String taskId,
                       String runId, String goal, String scope, String risk,
                       PlannerDraft.Access granted, boolean dryRun) throws Exception {
        try (var execution = dryRun ? WorktreeLease.preview() : WorktreeLease.acquire(root, runId)) {
            Objects.requireNonNull(execution);
            if (!dryRun) {
                TaskLoop.settleFinishedOrcaWorkers(root, user, processes, true);
                WorktreeLease.requireLocalDispatch(root);
            }
            return runOwned(root, project, user, taskId, runId, goal, scope, risk, granted, dryRun);
        }
    }

    private Outcome runOwned(Path root, ProjectConfig project, UserConfig user, String taskId,
                             String runId, String goal, String scope, String risk,
                             PlannerDraft.Access granted, boolean dryRun) throws Exception {
        if (amendment == null) {
            return prepare(root, project, user, taskId, runId, goal, scope, risk, granted, dryRun);
        }
        Outcome outcome = null;
        try {
            outcome = prepare(root, project, user, taskId, runId, goal, scope, risk, granted, dryRun);
            return outcome;
        } finally {
            if (outcome == null || !outcome.ok()) {
                withdrawAmendment(root.resolve(".oseer/tasks").resolve(taskId + ".yaml"));
            }
        }
    }

    private void withdrawAmendment(Path taskFile) {
        if (amendedText == null) return;
        try {
            String now = Files.readString(taskFile, StandardCharsets.UTF_8);
            if (now.equals(amendedText)) {
                Files.writeString(taskFile, amendment.before(), StandardCharsets.UTF_8);
                progress.line("      the amendment was withdrawn; the contract is as it was");
            } else if (!now.equals(amendment.before())) {
                progress.line("      the contract was edited by someone else while the amendment was "
                        + "read; it is left as they wrote it");
            }
        } catch (IOException unreadable) {
            progress.line("      could not put the contract back after the amendment failed: "
                    + unreadable.getMessage() + "; check " + taskFile);
        } finally {
            amendedText = null;
        }
    }

    private Outcome prepare(Path root, ProjectConfig project, UserConfig user, String taskId,
                            String runId, String goal, String scope, String risk,
                            PlannerDraft.Access granted, boolean dryRun) throws Exception {
        ConfigLoader.Loaded loaded = bootstrap(root, project, taskId, goal, scope, risk);
        Path context = PreparationContextBuilder.writeContext(root, runId, goal, granted, project);
        if (amendment != null) PreparationContextBuilder.appendAmendment(context, amendment);
        GitRepository git = new GitRepository(root, processes);
        GitRepository.WorkingTreeSnapshot baseline = snapshotOrNull(git);
        Bootstrap gate = new Bootstrap(chain);
        if (!dryRun) workspace.state(Workspace.State.RUNNING);
        RoleRunner roles = new RoleRunner(processes, gate).atStage(STAGE_PREPARE).observing(workspace::activity);
        override.pin(roles);
        roles.overlay(override);

        Spend spent = new Spend(0, 0, 0);
        int protocolAttempts = 0;
        int redrafts = 0;
        // Its own allowance: a scenario fix must not use up the redraft a plan review is owed
        // (live 2026-12-12: the review's three objections then stopped the run unanswered).
        int scenarioRedrafts = 0;
        // The plan review's last objections: a scenario repair carries them on, or the planner
        // drops what the review asked for while fixing the grammar.
        List<Map<String, Object>> reviewAsked = List.of();
        Path plannerContext = context;
        List<Map<String, Object>> reviewRounds = new ArrayList<>();
        Set<String> plannerVendors = new LinkedHashSet<>();
        Set<String> plannerProfiles = new LinkedHashSet<>();
        boolean plannerProvenanceKnown = true;
        if (amendment != null && amendment.priorWriters() != null) {
            plannerVendors.addAll(amendment.priorWriters().vendors());
            plannerProfiles.addAll(amendment.priorWriters().profiles());
            plannerProvenanceKnown = amendment.priorWriters().known();
        }

        String overlayIssue = overlayProblem(root, user, roles, override);
        if (overlayIssue != null) {
            return fail("run_override_invalid", overlayIssue, null, spent, reviewRounds);
        }

        String writableJudge = writableJudge(roles, user, STAGE_PLAN_REVIEW, "plan_reviewer");
        if (writableJudge != null) {
            return fail(RoleResolver.JUDGE_NOT_READ_ONLY, writableJudge, null, spent, reviewRounds);
        }
        if (reviewsPlans(user) && override.pinnedProfile(STAGE_PLAN_REVIEW) != null) {
            Map<String, String> refusedReviewer = roles.explainFill(
                    user, STAGE_PLAN_REVIEW, "plan_reviewer", RoleResolver.Writers.NONE, 0);
            if (refusedReviewer != null) {
                return fail("role_unresolved",
                        "pinned plan-review profile cannot fill role plan_reviewer: " + refusedReviewer,
                        null, spent, reviewRounds);
            }
        }

        Path existingTask = root.resolve(".oseer/tasks").resolve(taskId + ".yaml");
        String operatorBlocks = null;
        if (amendment == null && Files.isRegularFile(existingTask)) {
            operatorBlocks = Files.readString(existingTask, StandardCharsets.UTF_8);
            // A browser contract the harness cannot run is no promise to keep: carried as the
            // person's block it replaced every redraft's scenarios, so a stopped plan's grammar
            // error survived each replan (live 2026-12-12). The planner writes them again.
            // Only a planner's own untouched draft: a person's visual_qa (required, preview
            // settings, scenarios that do run) is theirs, and a redraft could drop all of it.
            String unrunnable = scenarioProblem(root, taskId);
            if (unrunnable != null && PlannerDrafts.unedited(root, taskId)) {
                operatorBlocks = dev.oseer.config.PlannerDraft.withoutBlock(operatorBlocks, "visual_qa");
                progress.line("      the existing browser scenarios cannot run; the planner writes them again");
            }
        }

        while (true) {
            progress.line("prep  planner  one read-only call, no repair"
                    + (redrafts > 0 ? " (redraft " + redrafts + " after the plan review objected)"
                            : scenarioRedrafts > 0 ? " (redraft of the browser scenarios)" : ""));
            RoleRunner.Outcome outcome;
            try {
                outcome = roles.atStage(STAGE_PREPARE).forDispatch(protocolAttempts + redrafts + scenarioRedrafts + 1)
                        .run(loaded, user, "planner", runId, null, plannerContext, dryRun);
            } catch (Exhausted exhausted) {
                return fail("budget_exhausted", exhausted.getMessage(), null, spent, reviewRounds);
            } catch (HomeCorpus.UnavailableException unavailable) {
                return fail("ledger_unavailable", unavailable.getMessage(), null, spent, reviewRounds);
            } catch (IllegalStateException unconfigured) {
                return new Outcome(false, "role_unresolved", String.valueOf(unconfigured.getMessage()),
                        null, null, spent.runs, spent.cost, spent.unpriced,
                        PlanReviewCoordinator.planReview(reviewRounds), List.copyOf(calls),
                        spent.tokens, spent.unmetered);
            }
            spent = spent.plus(account(outcome));
            noteCall("planner", protocolAttempts + redrafts + scenarioRedrafts + 1, outcome);

            if (dryRun) {
                return handleDryRun(loaded, user, runId, context, gate, roles, outcome, spent, reviewRounds,
                        plannerVendors, plannerProfiles, plannerProvenanceKnown);
            }

            boolean mutated = movedSince(git, baseline);
            if ((!outcome.ok() && PROTOCOL.equals(protocolCode(outcome))) || mutated) {
                protocolAttempts++;
                progress.line("      protocol failure  "
                        + (mutated && outcome.ok() ? PROTOCOL : outcome.code()) + "  draft discarded");
                if (baseline == null) {
                    return fail(PROTOCOL, "planner mutated the worktree; Overseer has no snapshot "
                            + "of the tree from before the call, so it will not restore and will "
                            + "not retry. read_only is enforced by a content fingerprint, not by "
                            + "the profile flag.", outcome, spent, reviewRounds);
                }
                try {
                    git.restoreWorkingTree(baseline);
                } catch (Exception cannotRestore) {
                    return fail(PROTOCOL, "planner mutated the worktree and only the planner's "
                            + "writes could not be discarded for a retry: " + cannotRestore.getMessage(),
                            outcome, spent, reviewRounds);
                }
                if (protocolAttempts <= PROTOCOL_RETRIES) {
                    gate.grantProtocolRetry();
                    progress.line("      retrying once, on a restored tree");
                    continue;
                }
                return fail(PROTOCOL, "planner mutated the worktree; the draft is discarded. "
                        + "read_only is enforced by a content fingerprint, not by the profile flag.",
                        outcome, spent, reviewRounds);
            }
            if (!outcome.ok()) {
                return fail(outcome.code(), String.valueOf(outcome.details() == null
                                ? outcome.code() : outcome.details().getOrDefault("message", outcome.code())),
                        outcome, spent, reviewRounds);
            }

            Map<String, Object> artifact = PlanReviewCoordinator.artifactOf(outcome, "planner");
            if (artifact == null) {
                return fail("role_artifact_unparseable", "planner returned no artifact to compile",
                        outcome, spent, reviewRounds);
            }
            List<String> schemaErrors = Schema.validate(artifact, Json.parse(UserSetup.plannerSchema()));
            if (!schemaErrors.isEmpty()) {
                return fail("role_artifact_schema_violation",
                        "planner draft failed the schema: " + String.join("; ", schemaErrors),
                        outcome, spent, reviewRounds);
            }

            TaskDraft.Written written;
            try {
                if (amendment != null) {
                    Path taskFile = root.resolve(".oseer/tasks").resolve(taskId + ".yaml");
                    String amended = PlannerDraft.amend(amendment.before(), artifact, project, taskFile.toString());
                    if (amended == null) {
                        return fail(AMENDMENT_EMPTY, "the planner added no named check and no browser "
                                + "scenario the contract did not already have; the contract is as it "
                                + "was, and the gaps go to a person", outcome, spent, reviewRounds);
                    }
                    Files.writeString(taskFile, amended, StandardCharsets.UTF_8);
                    amendedText = amended;
                    written = new TaskDraft.Written(taskFile, taskId, true);
                    progress.line("      amended " + written.file());
                } else {
                    written = PlannerDraft.write(root, taskId, goal, project, granted, artifact, operatorBlocks);
                    String issue = TaskDraft.applyMode(written, draftMode);
                    if (issue == null) issue = TaskDraft.applyBudgets(written, draftRoleRuns, draftCostUsd);
                    if (issue != null) return fail(DRAFT_INVALID, issue, outcome, spent, reviewRounds);
                    if (!dryRun) PlannerDrafts.record(root, runId, taskId, written.file());
                    progress.line("      compiled " + written.file());
                    // Browser scenarios the harness cannot run passed the plan review and made a
                    // "Plan ready" that the build's preflight refused (2026-12-12): the planner had
                    // written `aria-pressed=false` as a step. Checked here, sent back once.
                    String unrunnable = scenarioProblem(root, taskId);
                    if (unrunnable != null) {
                        // One scenario repair per draft the plan review asked for: a redraft that
                        // follows a reviewer's suggestion can break the scenarios again (live
                        // 2026-12-12, the reviewer proposed steps the harness has no word for).
                        if (scenarioRedrafts > redrafts) {
                            return fail(DRAFT_INVALID, "the draft's browser scenarios cannot run: " + unrunnable,
                                    outcome, spent, reviewRounds);
                        }
                        scenarioRedrafts++;
                        gate.grant(1);
                        if (!gate.hasRoom()) {
                            return fail("budget_exhausted", "the budget cannot fund a redraft of the browser scenarios",
                                    outcome, spent, reviewRounds);
                        }
                        Map<String, Object> finding = new LinkedHashMap<>();
                        finding.put("severity", "P1");
                        finding.put("category", "contract_gap");
                        finding.put("message", "A visual_qa scenario cannot run in the browser harness: " + unrunnable);
                        finding.put("expected", "every scenario is one string 'WxH: <step> -> <step>', e.g. "
                                + "'800x600: testid=next click -> css=#lamp-yellow.on visible'. A step is testid=, css=, "
                                + "role= or text= followed by visible, hidden, click, click@FX,FY (fractions of the "
                                + "element's box), focused or style=PROPERTY:VALUE (computed CSS, e.g. "
                                + "'css=#lamp-red.on style=background-color:#e53935'); or press=KEY; wait N; "
                                + "wait-for=MATCHER; no-console-errors. "
                                + "Every scenario needs a testid=, css= or role= step; text= alone names a control only "
                                + "by its copy. No text-equals, count or class step exists: check a state through a selector");
                        finding.put("actual", unrunnable);
                        finding.put("suggestion", "Rewrite the scenario with supported steps only, and move any check "
                                + "the grammar cannot express (an attribute value, a timing) to a named check or manual verification.");
                        boolean keep = written.existed();
                        if (!keep) Files.deleteIfExists(written.file());
                        List<Map<String, Object>> asked = new ArrayList<>(reviewAsked);
                        asked.add(finding);
                        plannerContext = PreparationContextBuilder.writeRedraftContext(
                                root, runId, goal, granted, project, asked, keep);
                        progress.line("      the draft's browser scenarios cannot run; sending them back to the planner once");
                        continue;
                    }
                }
            } catch (TaskDraft.TaskConflict conflict) {
                return fail("task_conflict", conflict.getMessage(), outcome, spent, reviewRounds);
            } catch (ConfigException invalid) {
                return fail(DRAFT_INVALID, invalid.getMessage(), outcome, spent, reviewRounds);
            }

            plannerProvenanceKnown &= recordPlannerEvidence(outcome, user, plannerVendors, plannerProfiles);
            String plannerVendor = canonicalVendorOf(outcome, user);
            RoleResolver.Writers plannerWriters = new RoleResolver.Writers(
                    plannerVendors, plannerProfiles, plannerProvenanceKnown, false);
            PreparationWriterEvidence.record(root, runId, taskId, written.file(), plannerWriters);
            if (!reviewsPlans(user)) {
                return done(true, "ok", null, outcome, written, spent, null);
            }

            String contractSha256 = GitRepository.sha256(written.file());

            gate.grant(1);
            Path reviewContext = PreparationContextBuilder.writeReviewContext(
                    root, runId, goal, written, artifact, reviewRounds.size() + 1, user, project);
            GitRepository.WorkingTreeSnapshot beforeReview = snapshotOrNull(git);
            progress.line("prep  plan-review  a second planner reads the compiled contract");
            RoleRunner.Outcome review;
            try {
                review = roles.atStage(STAGE_PLAN_REVIEW).forDispatch(reviewRounds.size() + 1)
                        .run(loaded, user, "plan_reviewer", runId, plannerWriters, reviewContext,
                                List.of(), false, RoleRunner.UNSTAGED);
            } catch (Exhausted exhausted) {
                return fail("budget_exhausted", exhausted.getMessage(), null, spent, reviewRounds);
            } catch (HomeCorpus.UnavailableException unavailable) {
                return fail("ledger_unavailable", unavailable.getMessage(), null, spent, reviewRounds);
            } catch (IllegalStateException unconfigured) {
                return done(false, "role_unresolved", String.valueOf(unconfigured.getMessage()),
                        null, written, spent, PlanReviewCoordinator.planReview(reviewRounds));
            }
            spent = spent.plus(account(review));
            noteCall("plan_reviewer", reviewRounds.size() + 1, review);
            if (movedSince(git, beforeReview) || "role_violated_read_only".equals(review.code())) {
                restoreQuietly(git, beforeReview);
                return fail("plan_reviewer_protocol_violation", "the plan reviewer mutated the "
                        + "worktree; its verdict is discarded. read_only is enforced by a content "
                        + "fingerprint, not by the profile flag.", review, spent, reviewRounds);
            }
            if (!review.ok()) {
                String code = reviewFailureCode(review);
                return fail(code, String.valueOf(review.details() == null
                                ? code : review.details().getOrDefault("message", code)),
                        review, spent, reviewRounds);
            }
            Map<String, Object> verdict = PlanReviewCoordinator.artifactOf(review, "plan_reviewer");
            if (verdict == null) {
                return fail("role_artifact_unparseable", "plan reviewer returned no artifact",
                        review, spent, reviewRounds);
            }
            List<String> verdictErrors = Schema.validate(verdict, Json.parse(UserSetup.planReviewerSchema()));
            if (!verdictErrors.isEmpty()) {
                return fail("role_artifact_schema_violation",
                        "plan review failed the schema: " + String.join("; ", verdictErrors),
                        review, spent, reviewRounds);
            }

            List<Map<String, Object>> blocking = PlanReviewCoordinator.blockingFindings(verdict);
            String verdictValue = String.valueOf(verdict.get("verdict"));
            String reviewerVendor = canonicalVendorOf(review, user);
            Object assurance = review.details() == null ? null : review.details().get("independence");
            Map<String, Object> round = new LinkedHashMap<>();
            round.put("round", (long) (reviewRounds.size() + 1));
            round.put("contract_sha256", contractSha256);
            round.put("planner_profile", outcome.profile());
            round.put("planner_vendor", plannerVendor);
            round.put("profile", review.profile());
            round.put("vendor", review.vendor());
            round.put("reviewer_profile", review.profile());
            round.put("reviewer_vendor", reviewerVendor);
            if (assurance != null) round.put("assurance", String.valueOf(assurance));
            round.put("verdict", verdictValue);
            round.put("blocking_findings", (long) blocking.size());
            round.put("findings", verdict.get("findings") instanceof List<?> list ? list : List.of());
            reviewRounds.add(round);

            if ("fail".equals(verdictValue) && blocking.isEmpty()) {
                return fail("plan_reviewer_protocol_violation",
                        "plan reviewer returned verdict 'fail' with no P1 blocking findings; "
                                + "fail requires at least one P1 finding",
                        review, spent, reviewRounds);
            }
            if ("pass".equals(verdictValue) && !blocking.isEmpty()) {
                return fail("plan_reviewer_protocol_violation",
                        "plan reviewer returned verdict 'pass' with " + blocking.size()
                                + " P1 blocking finding(s); any P1 finding requires verdict 'fail'",
                        review, spent, reviewRounds);
            }
            if (blocking.isEmpty() && "pass".equals(verdictValue)) {
                progress.line("      plan review passed" + (reviewRounds.size() > 1 ? " on the redraft" : ""));
                return done(true, "ok", null, outcome, written, spent, PlanReviewCoordinator.planReview(reviewRounds));
            }
            progress.line("      plan review objected: " + blocking.size() + " blocking finding(s)");
            if (amendment != null) {
                withdrawAmendment(written.file());
                if (redrafts >= REDRAFTS) {
                    return done(false, REVIEW_REMAINS,
                            PlanReviewCoordinator.reviewMessage(blocking, written)
                                    + " The amendment was withdrawn; the contract is as it was.",
                            review, written, spent, PlanReviewCoordinator.planReview(reviewRounds));
                }
                redrafts++;
                gate.grant(1);
                plannerContext = PreparationContextBuilder.writeRedraftContext(
                        root, runId, goal, granted, project, blocking, false);
                PreparationContextBuilder.appendAmendment(plannerContext, amendment);
                progress.line("      sending the objection back to the planner once");
                continue;
            }
            if (redrafts >= REDRAFTS) {
                return done(false, REVIEW_REMAINS, PlanReviewCoordinator.reviewMessage(blocking, written),
                        review, written, spent, PlanReviewCoordinator.planReview(reviewRounds));
            }
            redrafts++;
            gate.grant(1);
            if (!gate.hasRoom()) {
                return done(false, "budget_exhausted", "the budget cannot fund a redraft after plan review",
                        review, written, spent, PlanReviewCoordinator.planReview(reviewRounds));
            }
            boolean keepOperatorBlocks = written.existed();
            if (!keepOperatorBlocks) Files.deleteIfExists(written.file());
            reviewAsked = blocking;
            plannerContext = PreparationContextBuilder.writeRedraftContext(
                    root, runId, goal, granted, project, blocking, keepOperatorBlocks);
            progress.line("      sending the objection back to the planner once");
        }
    }

    /** What the browser harness says about the draft's scenarios, or null when they run or it cannot be asked. */
    private String scenarioProblem(Path root, String taskId) {
        try {
            return new dev.oseer.gate.VisualQaRunner(processes).contractProblem(new ConfigLoader().load(root, taskId));
        } catch (Exception unreadable) {
            return null;
        }
    }

    private Outcome handleDryRun(ConfigLoader.Loaded loaded, UserConfig user, String runId, Path context,
                                 Bootstrap gate, RoleRunner roles, RoleRunner.Outcome outcome,
                                 Spend spent, List<Map<String, Object>> reviewRounds,
                                 Set<String> plannerVendors, Set<String> plannerProfiles,
                                 boolean plannerProvenanceKnown) throws Exception {
        if (!outcome.ok()) {
            return fail(outcome.code(), "planner cannot be dispatched", outcome, spent, reviewRounds);
        }
        Map<String, Object> preview = null;
        if (reviewsPlans(user)) {
            plannerProvenanceKnown &= recordPlannerEvidence(outcome, user, plannerVendors, plannerProfiles);
            String plannerVendor = canonicalVendorOf(outcome, user);
            RoleResolver.Writers plannerWriters = new RoleResolver.Writers(
                    plannerVendors, plannerProfiles, plannerProvenanceKnown, false);
            gate.grant(1);
            RoleRunner.Outcome reviewer = roles.atStage(STAGE_PLAN_REVIEW).forDispatch(1)
                    .run(loaded, user, "plan_reviewer", runId, plannerWriters, context,
                            List.of(), true, RoleRunner.UNSTAGED);
            String reviewerCode = reviewer.ok() ? reviewer.code() : reviewFailureCode(reviewer);
            Map<String, Object> previewMap = new LinkedHashMap<>();
            previewMap.put("dry_run", true);
            previewMap.put("planner_profile", outcome.profile());
            previewMap.put("planner_vendor", plannerVendor);
            previewMap.put("profile", String.valueOf(reviewer.profile()));
            previewMap.put("vendor", reviewer.vendor());
            previewMap.put("reviewer_profile", reviewer.profile());
            previewMap.put("reviewer_vendor", canonicalVendorOf(reviewer, user));
            Object assurance = reviewer.details() == null ? null : reviewer.details().get("independence");
            if (assurance != null) previewMap.put("assurance", String.valueOf(assurance));
            if (reviewer.details() != null) {
                if (reviewer.details().get("model") != null) previewMap.put("model", reviewer.details().get("model"));
                Object effort = reviewer.details().get("effort_requested");
                if (effort == null) effort = reviewer.details().get("effort");
                if (effort != null) previewMap.put("effort", effort);
            }
            previewMap.put("ok", reviewer.ok());
            previewMap.put("code", String.valueOf(reviewerCode));
            if (reviewer.rejected() != null && !reviewer.rejected().isEmpty()) {
                previewMap.put("rejected_profiles", reviewer.rejected());
            }
            preview = previewMap;
            if (!reviewer.ok()) {
                String message = reviewer.details() != null && reviewer.details().get("message") != null
                        ? String.valueOf(reviewer.details().get("message"))
                        : "plan reviewer cannot be dispatched";
                return new Outcome(false, reviewerCode, message, reviewer, null, 0, 0, 0, preview);
            }
        }
        return new Outcome(true, "dry_run", "planner dry-run; no contract compiled",
                outcome, null, 0, 0, 0, preview);
    }

    /** A cast row for a preparation role the dry run actually resolved. */
    public static Map<String, Object> castRow(String stage, String role, RoleRunner.Outcome outcome) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("stage", stage);
        row.put("role", role);
        if (outcome == null || !outcome.ok()) {
            row.put("unresolved", outcome == null ? "no outcome" : String.valueOf(outcome.code()));
            row.put("refused", outcome == null ? "unresolved" : String.valueOf(outcome.code()));
            if (outcome != null && outcome.profile() != null) row.put("profile", outcome.profile());
            return row;
        }
        row.put("profile", outcome.profile());
        row.put("vendor", outcome.vendor());
        copyModelEffort(row, outcome.details());
        return row;
    }

    /** A cast row for the plan-review preview map {@link #handleDryRun} already built. */
    public static Map<String, Object> castRow(String stage, String role, Map<String, Object> preview) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("stage", stage);
        row.put("role", role);
        if (preview == null || !Boolean.TRUE.equals(preview.get("ok"))) {
            row.put("unresolved", preview == null ? "no outcome" : String.valueOf(preview.get("code")));
            row.put("refused", preview == null || preview.get("code") == null ? "unresolved" : preview.get("code"));
            if (preview != null && preview.get("profile") != null) row.put("profile", preview.get("profile"));
            return row;
        }
        row.put("profile", preview.get("profile"));
        row.put("vendor", preview.get("vendor"));
        copyModelEffort(row, preview);
        return row;
    }

    private static void copyModelEffort(Map<String, Object> row, Map<String, Object> details) {
        if (details == null) return;
        if (details.get("model") != null) row.put("model", details.get("model"));
        Object effort = details.get("effort");
        if (effort == null) effort = details.get("effort_requested");
        if (effort != null) row.put("effort", effort);
    }

    /**
     * Collects effective planner developer evidence from recorded {@code vendor_attempts}
     * (including failovers and {@code developer_unproven}), falling back to dry-run details
     * when no live attempts ran. Returns true only when every attempt proved a non-generic developer.
     */
    private static boolean recordPlannerEvidence(RoleRunner.Outcome outcome, UserConfig user,
                                                 Set<String> vendors, Set<String> profiles) {
        if (outcome == null) return false;
        Map<String, Object> details = outcome.details();
        if (details != null && details.get("vendor_attempts") instanceof List<?> attempts && !attempts.isEmpty()) {
            boolean proven = !Boolean.TRUE.equals(details.get("developer_unproven"));
            for (Object item : attempts) {
                if (!(item instanceof Map<?, ?> attempt)) continue;
                if (attempt.get("profile") instanceof String p && !p.isBlank()) profiles.add(p);
                if (Boolean.TRUE.equals(attempt.get("developer_unproven"))) proven = false;
                String canonical = null;
                if (attempt.get("vendor") instanceof String v && !v.isBlank()) {
                    canonical = Profile.canonicalVendor(v);
                    if (ModelDeveloper.isUnprovenDeveloper(canonical)) {
                        proven = false;
                        canonical = null;
                    } else {
                        vendors.add(canonical);
                    }
                } else {
                    proven = false;
                }
                if (attempt.get("overlapping_vendors") instanceof List<?> overlapping) {
                    for (Object ov : overlapping) {
                        if (ov instanceof String name && !name.isBlank()) {
                            String ovCanonical = Profile.canonicalVendor(name);
                            if (!ModelDeveloper.isUnprovenDeveloper(ovCanonical)) vendors.add(ovCanonical);
                        }
                    }
                }
            }
            return proven;
        }
        if (outcome.profile() != null && !outcome.profile().isBlank()) profiles.add(outcome.profile());
        boolean proven = details == null || !Boolean.TRUE.equals(details.get("developer_unproven"));
        Profile profile = (outcome.profile() != null && user != null)
                ? user.profiles().get(outcome.profile()) : null;
        String savedVendor = profile != null && profile.independenceVendor() != null
                && !profile.independenceVendor().isBlank()
                ? profile.independenceVendor() : Profile.canonicalVendor(outcome.vendor());
        Object requested = details == null ? null : details.get("model_requested");
        Object configured = requested != null ? requested : (details == null ? null : details.get("model"));
        String model = configured instanceof String m && !m.isBlank()
                ? m : (profile != null ? profile.model() : null);
        if (details != null && details.get("overlapping_vendors") instanceof List<?> overlapping) {
            for (Object ov : overlapping) {
                if (ov instanceof String name && !name.isBlank()) {
                    String ovCanonical = Profile.canonicalVendor(name);
                    if (!ModelDeveloper.isUnprovenDeveloper(ovCanonical)) vendors.add(ovCanonical);
                }
            }
        }
        if (ModelDeveloper.isUnprovenDeveloper(savedVendor)) {
            proven = false;
            String effective = details != null && details.get("effective_vendor") instanceof String e && !e.isBlank()
                    ? Profile.canonicalVendor(e) : ModelDeveloper.of(profile, model, user);
            if (effective != null && !ModelDeveloper.isUnprovenDeveloper(effective)) {
                vendors.add(effective);
            }
            return false;
        }
        if (profile != null && model != null && !model.equals(profile.model())) {
            String dev = ModelDeveloper.of(profile, model, user);
            if (dev != null && !ModelDeveloper.isUnprovenDeveloper(dev)) {
                vendors.add(dev);
                return proven;
            }
            return false;
        }
        vendors.add(savedVendor);
        String modelDev = ModelDeveloper.of(profile, model, user);
        if (modelDev != null && !modelDev.equals(savedVendor)) {
            vendors.add(modelDev);
            proven = false;
        }
        return proven;
    }

    private static String canonicalVendorOf(RoleRunner.Outcome outcome, UserConfig user) {
        if (outcome == null) return null;
        Map<String, Object> details = outcome.details();
        if (details != null && details.get("vendor_attempts") instanceof List<?> attempts && !attempts.isEmpty()) {
            String last = null;
            for (Object item : attempts) {
                if (item instanceof Map<?, ?> attempt && attempt.get("vendor") instanceof String v && !v.isBlank()) {
                    last = Profile.canonicalVendor(v);
                }
            }
            if (last != null) return last;
            return null;
        }
        if (details != null && details.get("effective_vendor") instanceof String effective && !effective.isBlank()) {
            return Profile.canonicalVendor(effective);
        }
        Profile profile = (outcome.profile() != null && user != null)
                ? user.profiles().get(outcome.profile()) : null;
        String savedVendor = profile != null && profile.independenceVendor() != null
                && !profile.independenceVendor().isBlank()
                ? profile.independenceVendor() : Profile.canonicalVendor(outcome.vendor());
        Object requested = details == null ? null : details.get("model_requested");
        Object configured = requested != null ? requested : (details == null ? null : details.get("model"));
        String model = configured instanceof String m && !m.isBlank()
                ? m : (profile != null ? profile.model() : null);
        if (ModelDeveloper.isUnprovenDeveloper(savedVendor)
                || (profile != null && model != null && !model.equals(profile.model()))) {
            String dev = ModelDeveloper.of(profile, model, user);
            if (dev != null) return dev;
            if (ModelDeveloper.isUnprovenDeveloper(savedVendor)) return null;
        }
        return savedVendor;
    }

    private static String reviewFailureCode(RoleRunner.Outcome review) {
        if ("role_unresolved".equals(review.code()) && review.rejected() != null
                && !review.rejected().isEmpty()
                && review.rejected().values().stream().allMatch(RoleResolver::isIndependenceReason)) {
            return "independent_review_unavailable";
        }
        return review.code();
    }

    private static String protocolCode(RoleRunner.Outcome outcome) {
        return "role_violated_read_only".equals(outcome.code()) ? PROTOCOL : outcome.code();
    }

    private static boolean movedSince(GitRepository git, GitRepository.WorkingTreeSnapshot baseline) {
        if (baseline == null) return false;
        try {
            return !git.matchesSnapshot(baseline);
        } catch (Exception cannotTell) {
            LOG.debug("Working tree snapshot comparison failed; treating as mutated", cannotTell);
            return true;
        }
    }

    private static GitRepository.WorkingTreeSnapshot snapshotOrNull(GitRepository git) {
        try {
            return git.snapshotWorkingTree();
        } catch (Exception cannotSnapshot) {
            LOG.debug("Working tree snapshot unavailable before preparation call", cannotSnapshot);
            return null;
        }
    }

    private static void restoreQuietly(GitRepository git, GitRepository.WorkingTreeSnapshot baseline) {
        if (baseline == null) return;
        try {
            git.restoreWorkingTree(baseline);
        } catch (Exception cannotRestore) {
            LOG.debug("Failed to restore working tree after plan-reviewer violation", cannotRestore);
        }
    }

    private Outcome fail(String code, String message, RoleRunner.Outcome role, Spend spent,
                         List<Map<String, Object>> reviewRounds) {
        return done(false, code, message, role, null, spent, PlanReviewCoordinator.planReview(reviewRounds));
    }

    private Outcome done(boolean ok, String code, String message, RoleRunner.Outcome role,
                         TaskDraft.Written written, Spend spent, Map<String, Object> planReview) {
        if (!ok) workspace.state(Workspace.State.WAITING_FOR_HUMAN);
        return new Outcome(ok, code, message, role, written, spent.runs, spent.cost, spent.unpriced,
                planReview, List.copyOf(calls), spent.tokens, spent.unmetered);
    }

    private void noteCall(String role, int attempt, RoleRunner.Outcome outcome) {
        if (outcome != null) calls.add(PlanReviewCoordinator.callStep(role, attempt, outcome));
    }

    // ---- Package-private & public compatibility facades ----

    static String writableJudge(RoleRunner roles, UserConfig user, String stage, String role) {
        return PlanReviewCoordinator.writableJudge(roles, user, stage, role);
    }

    static Spend account(RoleRunner.Outcome outcome) {
        return PlanReviewCoordinator.account(outcome);
    }

    public static PlannerLimits plannerLimits(Path root, ProjectConfig project, String taskId) {
        return PreparationContextBuilder.plannerLimits(root, project, taskId);
    }

    static ConfigLoader.Loaded bootstrap(Path root, ProjectConfig project, String taskId,
                                         String goal, String scope, String risk) {
        return PreparationContextBuilder.bootstrap(root, project, taskId, goal, scope, risk);
    }

    static final class Bootstrap implements RoleRunner.DispatchGate {
        private final RoleRunner.DispatchGate chain;
        private int remaining = 1;
        private int protocolRetries = PROTOCOL_RETRIES;

        Bootstrap() { this(() -> {}); }

        Bootstrap(RoleRunner.DispatchGate chain) { this.chain = chain; }

        @Override public void requireDispatch() {
            if (remaining <= 0) throw new Exhausted("planner bootstrap allows one call with no repair");
            chain.requireDispatch();
            remaining--;
        }

        @Override public boolean hasRoom() { return remaining > 0 && chain.hasRoom(); }
        @Override public Duration wallClockCap() { return chain.wallClockCap(); }
        @Override public void requireRetryWait(long pauseMillis) { chain.requireRetryWait(pauseMillis); }
        @Override public void reserve(Double declaredBound) { chain.reserve(declaredBound); }
        @Override public void settleAttempt(Object costUsd, Double declaredBound) {
            chain.settleAttempt(costUsd, declaredBound);
        }
        @Override public void settleAttempt(Object costUsd, Double declaredBound, Long tokens) {
            chain.settleAttempt(costUsd, declaredBound, tokens);
        }
        @Override public void release() { chain.release(); }

        void grantProtocolRetry() {
            if (protocolRetries <= 0) return;
            protocolRetries--;
            remaining++;
        }

        void grant(int calls) { remaining += Math.max(0, calls); }
    }

    @SuppressWarnings("serial")
    static final class Exhausted extends RuntimeException {
        Exhausted(String message) { super(message); }
    }
}
