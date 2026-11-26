package dev.oseer.run;

import dev.oseer.config.ConfigException;
import dev.oseer.config.ConfigLoader;
import dev.oseer.config.PlannerDraft;
import dev.oseer.config.ProjectConfig;
import dev.oseer.config.TaskDraft;
import dev.oseer.config.TaskSpec;
import dev.oseer.config.UserConfig;
import dev.oseer.config.UserSetup;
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
            List<Map<String, Object>> calls) {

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

    public record Amendment(String before, List<Map<String, Object>> gaps) {}

    public record PlannerLimits(TaskSpec.Budget budget, long timeoutMinutes) {}

    record Spend(int runs, double cost, int unpriced) {
        Spend plus(Spend other) {
            return new Spend(runs + other.runs, cost + other.cost, unpriced + other.unpriced);
        }
    }

    private final ProcessRunner processes;
    private final Progress progress;
    private Amendment amendment;
    private String amendedText;
    private RoleRunner.DispatchGate chain = () -> {};
    private Workspace workspace = Workspace.NONE;
    private String draftMode;
    private Long draftRoleRuns;
    private Double draftCostUsd;
    private final List<Map<String, Object>> calls = new ArrayList<>();

    public Preparation(ProcessRunner processes, Progress progress) {
        this.processes = processes;
        this.progress = progress == null ? Progress.SILENT : progress;
    }

    Preparation withDraftOptions(String mode, Long maxRoleRuns, Double maxCostUsd) {
        this.draftMode = mode;
        this.draftRoleRuns = maxRoleRuns;
        this.draftCostUsd = maxCostUsd;
        return this;
    }

    public Preparation withWorkspace(Workspace workspace) {
        this.workspace = workspace == null ? Workspace.NONE : Workspace.guarded(workspace);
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
            if (!dryRun) WorktreeLease.requireLocalDispatch(root);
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
        RoleRunner roles = new RoleRunner(processes, gate).atStage("prepare").observing(workspace::activity);

        Spend spent = new Spend(0, 0, 0);
        int protocolAttempts = 0;
        int redrafts = 0;
        Path plannerContext = context;
        List<Map<String, Object>> reviewRounds = new ArrayList<>();

        String writableJudge = writableJudge(roles, user, "plan-review", "plan_reviewer");
        if (writableJudge != null) {
            return fail(RoleResolver.JUDGE_NOT_READ_ONLY, writableJudge, null, spent, reviewRounds);
        }

        Path existingTask = root.resolve(".oseer/tasks").resolve(taskId + ".yaml");
        String operatorBlocks = null;
        if (amendment == null && Files.isRegularFile(existingTask)) {
            operatorBlocks = Files.readString(existingTask, StandardCharsets.UTF_8);
        }

        while (true) {
            progress.line("prep  planner  one read-only call, no repair"
                    + (redrafts > 0 ? " (redraft " + redrafts + " after the plan review objected)" : ""));
            RoleRunner.Outcome outcome;
            try {
                outcome = roles.atStage("prepare").forDispatch(protocolAttempts + redrafts + 1)
                        .run(loaded, user, "planner", runId, null, plannerContext, dryRun);
            } catch (Exhausted exhausted) {
                return fail("budget_exhausted", exhausted.getMessage(), null, spent, reviewRounds);
            } catch (HomeCorpus.UnavailableException unavailable) {
                return fail("ledger_unavailable", unavailable.getMessage(), null, spent, reviewRounds);
            } catch (IllegalStateException unconfigured) {
                return new Outcome(false, "role_unresolved", String.valueOf(unconfigured.getMessage()),
                        null, null, spent.runs, spent.cost, spent.unpriced,
                        PlanReviewCoordinator.planReview(reviewRounds));
            }
            spent = spent.plus(account(outcome));
            noteCall("planner", protocolAttempts + redrafts + 1, outcome);

            if (dryRun) {
                return handleDryRun(loaded, user, runId, context, gate, roles, outcome, spent, reviewRounds);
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
                    progress.line("      compiled " + written.file());
                }
            } catch (TaskDraft.TaskConflict conflict) {
                return fail("task_conflict", conflict.getMessage(), outcome, spent, reviewRounds);
            } catch (ConfigException invalid) {
                return fail(DRAFT_INVALID, invalid.getMessage(), outcome, spent, reviewRounds);
            }

            if (!reviewsPlans(user)) {
                return done(true, "ok", null, outcome, written, spent, null);
            }

            gate.grant(1);
            Path reviewContext = PreparationContextBuilder.writeReviewContext(
                    root, runId, goal, written, artifact, reviewRounds.size() + 1, user, project);
            GitRepository.WorkingTreeSnapshot beforeReview = snapshotOrNull(git);
            progress.line("prep  plan-review  a second planner reads the compiled contract");
            RoleRunner.Outcome review;
            try {
                review = roles.atStage("plan-review").forDispatch(reviewRounds.size() + 1)
                        .run(loaded, user, "plan_reviewer", runId, null, reviewContext, false);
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
                return fail(review.code(), String.valueOf(review.details() == null
                                ? review.code() : review.details().getOrDefault("message", review.code())),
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
            Map<String, Object> round = new LinkedHashMap<>();
            round.put("round", (long) (reviewRounds.size() + 1));
            round.put("profile", review.profile());
            round.put("vendor", review.vendor());
            round.put("verdict", verdict.get("verdict"));
            round.put("blocking_findings", (long) blocking.size());
            round.put("findings", verdict.get("findings") instanceof List<?> list ? list : List.of());
            reviewRounds.add(round);
            if (blocking.isEmpty() && !"fail".equals(verdict.get("verdict"))) {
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
            plannerContext = PreparationContextBuilder.writeRedraftContext(
                    root, runId, goal, granted, project, blocking, keepOperatorBlocks);
            progress.line("      sending the objection back to the planner once");
        }
    }

    private Outcome handleDryRun(ConfigLoader.Loaded loaded, UserConfig user, String runId, Path context,
                                 Bootstrap gate, RoleRunner roles, RoleRunner.Outcome outcome,
                                 Spend spent, List<Map<String, Object>> reviewRounds) throws Exception {
        if (!outcome.ok()) {
            return fail(outcome.code(), "planner cannot be dispatched", outcome, spent, reviewRounds);
        }
        Map<String, Object> preview = null;
        if (reviewsPlans(user)) {
            gate.grant(1);
            RoleRunner.Outcome reviewer = roles.atStage("plan-review").forDispatch(1)
                    .run(loaded, user, "plan_reviewer", runId, null, context, true);
            preview = Map.of("dry_run", true, "profile", String.valueOf(reviewer.profile()),
                    "ok", reviewer.ok(), "code", String.valueOf(reviewer.code()));
            if (!reviewer.ok()) {
                return new Outcome(false, reviewer.code(), "plan reviewer cannot be dispatched",
                        reviewer, null, 0, 0, 0, preview);
            }
        }
        return new Outcome(true, "dry_run", "planner dry-run; no contract compiled",
                outcome, null, 0, 0, 0, preview);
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
                planReview, List.copyOf(calls));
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
