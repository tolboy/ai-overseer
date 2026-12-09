package dev.oseer.run;

import dev.oseer.approval.ApprovalStore;
import dev.oseer.approval.HumanDecision;
import dev.oseer.config.ConfigLoader;
import dev.oseer.config.TaskSpec;
import dev.oseer.config.UserConfig;
import dev.oseer.config.Workflow;
import dev.oseer.core.Maps;
import dev.oseer.core.Preconditions;
import dev.oseer.json.Json;
import dev.oseer.ledger.EvidenceLedger;
import dev.oseer.role.RoleContract;
import dev.oseer.role.RoleResolver;
import dev.oseer.role.RoleRunner;
import dev.oseer.run.TaskLoop.Continuation;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static dev.oseer.run.WorkflowAdmission.judgesCandidate;

/**
 * Walks the declared workflow chain. Every routing decision here is a counter, an exit code,
 * or a declared condition; nothing asks a model what to do next, and nothing lands anything.
 *
 * <p>Delegates ladder management to {@link EscalationTracker}, finding lifecycle and coverage to
 * {@link ReviewTracker}, repair/reviewer context packages to {@link BriefingComposer}, and
 * repair admission checks to {@link RepairGuard}.
 */
final class WorkflowEngine {

    private final WorkflowPlan plan;
    private final CandidateBaseline baseline;
    private final WorkflowEvidence evidence;
    private final RunBudget budget;
    private final RoleRunner roles;
    private final WorkflowChecks checks;
    private final StageProgress progress;
    private final CandidateWriters candidateWriters;
    private final WriterContinuation writerContinuation;
    private final EscalationTracker escalation;
    private final ReviewTracker reviews;
    private final BriefingComposer briefings;
    private final RepairGuard repairGuard;

    private final ConfigLoader.Loaded loaded;
    private final UserConfig user;
    private final TaskSpec.ResolvedTask task;
    private final Workflow workflow;
    private final boolean dryRun;
    private final EvidenceLedger ledger;
    private final String runId;
    private final List<Map<String, Object>> steps;
    private final Map<String, Object> summary;
    private final Continuation carried;

    private final List<Map<String, Object>> skipped = new ArrayList<>();
    /** Reviewer profiles that already judged this candidate in an earlier stage of the same role. */
    private final Set<String> readersThisCandidate = new LinkedHashSet<>();
    private final Set<String> completed = new LinkedHashSet<>();
    private final Set<String> staleAfterFix = new LinkedHashSet<>();
    private final Set<String> reusedStages = new LinkedHashSet<>();
    private final List<String> objectingStages = new ArrayList<>();

    private String deferredFindingsStop;
    private int attempt;
    /** #31: the audit's findings, handed to the implementer's first dispatch. */
    private Path auditContext;

    WorkflowEngine(WorkflowPlan plan, CandidateBaseline baseline, WorkflowEvidence evidence,
                   RunBudget budget, RoleRunner roles, WorkflowChecks checks, StageProgress progress)
            throws Exception {
        this.plan = Preconditions.requireNonNull(plan, "plan");
        this.baseline = Preconditions.requireNonNull(baseline, "baseline");
        this.evidence = Preconditions.requireNonNull(evidence, "evidence");
        this.budget = Preconditions.requireNonNull(budget, "budget");
        this.roles = Preconditions.requireNonNull(roles, "roles");
        this.checks = Preconditions.requireNonNull(checks, "checks");
        this.progress = Preconditions.requireNonNull(progress, "progress");

        this.loaded = plan.loaded();
        this.user = plan.user();
        this.task = plan.task();
        this.workflow = plan.workflow();
        this.dryRun = plan.dryRun();
        this.ledger = evidence.ledger();
        this.runId = evidence.runId();
        this.steps = evidence.steps();
        this.summary = evidence.summary();
        this.carried = evidence.continuation();

        this.candidateWriters = new CandidateWriters(loaded.root(), runId, task,
                baseline.diffBaseCommit(), summary);
        this.writerContinuation = new WriterContinuation(evidence, baseline);
        this.reviews = new ReviewTracker(loaded.root(), user, task, baseline, candidateWriters,
                progress, steps, summary, carried);
        this.candidateWriters.restore(carried, baseline::hasSourceChanges);
        this.escalation = new EscalationTracker(loaded.root(), user, workflow, roles,
                progress, summary, carried, budget);
        this.briefings = new BriefingComposer(task, budget, reviews);
        this.repairGuard = new RepairGuard(plan, budget, roles, candidateWriters, progress, summary);
        roles.occupying(progress::named);
        roles.alsoObserving(progress::saw);
    }

    int attempt() {
        return attempt;
    }

    long fixRoundsUsed() {
        return budget.inherited().fixAttempts() + attempt;
    }

    List<Map<String, Object>> skipped() {
        return List.copyOf(skipped);
    }

    void run() throws Exception {
        escalation.requireAvailable();
        List<Workflow.Stage> stages = workflow.stages();
        if (task.auditFirst()) auditContext = audit();
        for (int index = 0; index < stages.size(); index++) {
            Workflow.Stage stage = stages.get(index);
            String reason = plan.skipReason(stage);
            if (reason == null) reason = secondOpinionSkipReason(stage);
            if (reason != null) {
                // Not dispatched, so its strict-cap bound is not owed. A second opinion skipped
                // here was reserved at preflight (round-3 follow-up to #67).
                budget.forgo(stage.name());
                progress.line("[" + (index + 1) + "/" + stages.size() + "] "
                        + RunNarration.pad(stage.name(), 10) + "skipped: " + reason);
                skipped.add(Map.of("stage", stage.name(), "reason", reason));
                summary.put("skipped_stages", List.copyOf(skipped));
                continue;
            }
            runStage(stage, index);
        }
        if (deferredFindingsStop != null) throw new StopException(deferredFindingsStop);
        // The chain is otherwise finished, which is what becomes ready_for_human. A kept
        // writer tree still needs a machine-gates receipt from this run; checked here, after
        // the stages have had their chance to produce one, not when the writer is skipped.
        refuseUngatedKeptTree();
    }

    private void runStage(Workflow.Stage stage, int index) throws Exception {
        StageOutcome outcome = execute(stage);
        if (dryRun) return;
        if (outcome instanceof StageOutcome.Reused) {
            finished(stage);
            return;
        }

        stopIfOnlyTheDesktopFailed(stage, outcome);
        while (outcome.failed() && "fix".equals(stage.onFail())
                && RunFailurePolicy.canRepair(stage, outcome)
                && fixRoundsUsed() < task.maxFixAttempts()) {
            fixRound(stage, index, failureContext(stage, outcome));
            outcome = execute(stage);
            stopIfOnlyTheDesktopFailed(stage, outcome);
        }
        if (outcome.failed()) throw new StopException(terminalReason(stage, outcome));
        if (!judgesCandidate(stage, task)) {
            finished(stage);
            return;
        }

        RoleRunner.Outcome reviewed = ((StageOutcome.Role) outcome).outcome();
        long blocking = reviews.recordFindings(stage, reviewed, attempt, staleAfterFix,
                escalation::recordBlockingReview);
        while (reviews.repairableFindings(stage) > 0 && "fix".equals(stage.onFindings())
                && fixRoundsUsed() < task.maxFixAttempts()
                && (reviews.blockingRepairable(stage) > 0
                        || repairGuard.optionalRepairAffordable(stage, index))) {
            escalation.maybeEscalate(stage, attempt, candidateWriters,
                    () -> reviews.noteNonactionableStop(stage));
            fixRound(stage, index, RepairBrief.reviewContext(loaded.root(), reviewed,
                    reviews.repairSeverities(), task.manualVerification(),
                    task.acceptanceEvidence().recordsRealAcceptance()));
            outcome = execute(stage);
            if (outcome.failed()) throw new StopException(terminalReason(stage, outcome));
            reviewed = ((StageOutcome.Role) outcome).outcome();
            blocking = reviews.recordFindings(stage, reviewed, attempt, staleAfterFix,
                    escalation::recordBlockingReview);
            reviews.requireFindingsProgress(stage, attempt);
        }
        if (blocking > 0) {
            if (task.reviewOnly()) {
                objectingStages.add(stage.name());
                summary.put("objecting_stages", List.copyOf(objectingStages));
                if (deferredFindingsStop == null) deferredFindingsStop = stage.findingsReason();
                return;
            }
            if (escalation.ladderExhausted()) {
                throw escalation.qualityExhausted(stage, () -> reviews.noteNonactionableStop(stage));
            }
            reviews.noteNonactionableStop(stage);
            throw new StopException(stage.findingsReason());
        }
        finished(stage);
    }

    /**
     * A writer whose only failures were host-desktop tests the baseline passed outside its
     * sandbox stops as an environment problem, before a fix round pays another writer to hit
     * the same wall. The person can keep the tree with {@code advance-to-gates}.
     */
    private void stopIfOnlyTheDesktopFailed(Workflow.Stage stage, StageOutcome outcome) {
        if (outcome instanceof StageOutcome.Role role && outcome.failed()) {
            stopIfOnlyTheDesktopFailed(stage, role.outcome());
        }
    }

    private void stopIfOnlyTheDesktopFailed(Workflow.Stage stage, RoleRunner.Outcome outcome) {
        // An earlier subtask, or a stage that still has a later implementer after it, is
        // not "only the desktop": writer work remains, and advance-to-gates would skip it.
        if (writerWorkRemains(stage)) return;
        // advance-to-gates keeps the tree so a later machine-gates stage can verify it on
        // the host. With none active after this writer, that answer would offer a success
        // the gates never ran, so the stop stays an ordinary writer failure.
        if (!activeMachineGatesFollow(stage)) return;
        boolean candidatePresent;
        try {
            // changedSourcePaths throws when git cannot be read. hasSourceChanges returns
            // true on that error, which would classify a stop whose candidate is unproven.
            candidatePresent = outcome != null && !outcome.ok() && !baseline.changedSourcePaths().isEmpty();
        } catch (Exception unreadable) {
            return;
        }
        Map<String, Object> evidence = HostDesktopBlock.classify(outcome, summary, candidatePresent);
        if (evidence == null) return;
        evidence.put("stage", stage.name());
        summary.put("environment_block", evidence);
        progress.line("      " + RunNarration.pad(stage.name(), 10) + "the writer's only failures need "
                + "the host desktop, which the baseline passed; stopping as environment, not work");
        throw new StopException(HostDesktopBlock.REASON);
    }

    /**
     * Writer work still owed after this stop. A failing subtask that is not the last one,
     * or any stage that sits before the last implementer when the workflow has more than
     * one, must stay an ordinary writer failure.
     */
    private boolean writerWorkRemains(Workflow.Stage stage) {
        if (!steps.isEmpty()) {
            Map<String, Object> last = steps.getLast();
            if (last.get("subtask_index") instanceof Number index
                    && last.get("subtasks_total") instanceof Number total
                    && index.longValue() < total.longValue()) {
                return true;
            }
        }
        List<Workflow.Stage> writers = workflow.stagesFor("implementer");
        if (writers.size() <= 1) return false;
        int lastAt = workflow.stages().indexOf(writers.get(writers.size() - 1));
        int stageAt = workflow.stages().indexOf(stage);
        // A stage we cannot place fails closed: do not offer advance-to-gates.
        if (lastAt < 0 || stageAt < 0) return true;
        return stageAt < lastAt;
    }

    /**
     * An active machine-gates stage later than the writer that just stopped.
     * A stage whose {@code when} does not hold will not run, so it is not active.
     * A writer this chain cannot place fails closed and does not offer advance-to-gates.
     */
    private boolean activeMachineGatesFollow(Workflow.Stage stage) {
        Workflow.Stage writer = stage;
        if (stage.kind() != Workflow.Kind.ROLE || !"implementer".equals(stage.role())) {
            writer = writerStageOf(stage.fixWith());
        }
        if (writer == null) return false;
        List<Workflow.Stage> stages = workflow.stages();
        int writerAt = stages.indexOf(writer);
        if (writerAt < 0) return false;
        for (int index = writerAt + 1; index < stages.size(); index++) {
            Workflow.Stage later = stages.get(index);
            if (later.kind() == Workflow.Kind.MACHINE_GATES && plan.skipReason(later) == null) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@code advance-to-gates}: the writer's tree from the run this continues is kept as the
     * person saw it, and the first pass does not dispatch any writer stage. Refused, before
     * any writer is skipped, when the decision is not that answer on that reason for this
     * task, or the tree, diff base or contract moved.
     */
    private Map<String, Object> keptWriterTree(Workflow.Stage stage, String role) throws Exception {
        if (!"implementer".equals(role) || attempt != 0 || carried == null || !carried.writerKept()) {
            return null;
        }
        if (!baseline.hasSourceChanges()) throw new StopException("kept_writer_tree_empty");
        String refused = keptTreeRefusal();
        if (refused != null) {
            summary.put("kept_writer_tree", Map.of("from_run", carried.fromRunId(), "refused", refused));
            throw new StopException("kept_writer_tree_changed");
        }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("step", role);
        row.put("stage", stage.name());
        row.put("attempt", 0L);
        row.put("ok", true);
        row.put("code", "writer_tree_kept");
        row.put("kept_from_run", carried.fromRunId());
        row.put("decision", HumanDecision.ADVANCE_TO_GATES);
        row.put("candidate_fingerprint", baseline.fingerprint());
        return row;
    }

    /** Why this run may not keep the prior writer's tree, or null when the binding holds. */
    private String keptTreeRefusal() {
        HumanDecision decision;
        try {
            decision = new ApprovalStore(loaded.root()).read(carried.fromRunId());
        } catch (Exception unreadable) {
            return "the advance-to-gates decision cannot be read";
        }
        if (decision.state() != HumanDecision.State.RESOLVED) {
            return "the advance-to-gates decision is not resolved";
        }
        if (!HumanDecision.ADVANCE_TO_GATES.equals(decision.decision())) {
            return "the recorded decision is not advance-to-gates";
        }
        if (!HumanDecision.WRITER_BLOCKED_BY_HOST_DESKTOP.equals(decision.reason())) {
            return "advance-to-gates is not bound to a host-desktop stop";
        }
        if (!task.id().equals(decision.taskId())) {
            return "the decision belongs to another task";
        }
        String current = baseline.fingerprint();
        String expected = decision.candidateFingerprint();
        if (expected == null || current == null || !expected.equals(current)) {
            return "the worktree changed since the advance-to-gates decision";
        }
        try {
            Path prior = loaded.root().resolve(".oseer/runs").resolve(carried.fromRunId())
                    .resolve("task-run.json");
            Map<String, Object> priorSummary = Json.parseObject(Files.readString(prior));
            if (!Objects.equals(summary.get("diff_base_commit"), priorSummary.get("diff_base_commit"))
                    || !Objects.equals(summary.get("contract_sha256"), priorSummary.get("contract_sha256"))) {
                return "the diff base or contract changed since the advance-to-gates decision";
            }
        } catch (Exception unreadable) {
            return "the prior run cannot prove the same diff base and contract";
        }
        return null;
    }

    /**
     * advance-to-gates may be offered to a person only after a machine-gates stage has
     * passed the kept tree in this run. The project baseline is not that receipt: it ran
     * before the writer. A chain that skipped the stage, or never declared one, must not
     * become ready_for_human. Ordinary runs, and a dry run, are not this path.
     */
    private void refuseUngatedKeptTree() {
        if (dryRun || carried == null || !carried.writerKept()) return;
        if (machineGatesPassedThisRun()) return;
        Map<String, Object> refused = new LinkedHashMap<>();
        if (carried.fromRunId() != null) refused.put("from_run", carried.fromRunId());
        refused.put("refused", "no machine-gates stage passed on the kept tree in this run");
        summary.put("kept_writer_tree", refused);
        progress.line("      kept writer tree has no passing machine-gates receipt in this run; "
                + "not offering it as ready");
        throw new StopException("kept_writer_tree_ungated");
    }

    /** A machine-gates stage that finished in this run and left a passing receipt. */
    private boolean machineGatesPassedThisRun() {
        Set<String> passed = new LinkedHashSet<>();
        for (Workflow.Stage stage : workflow.stages()) {
            if (stage.kind() == Workflow.Kind.MACHINE_GATES && completed.contains(stage.name())) {
                passed.add(stage.name());
            }
        }
        if (passed.isEmpty()) return false;
        for (Map<String, Object> step : steps) {
            if (!Boolean.TRUE.equals(step.get("ok"))) continue;
            if (Boolean.TRUE.equals(step.get("dry_run")) || Boolean.TRUE.equals(step.get("reused"))) {
                continue;
            }
            // GateStage labels every machine-gates dispatch "gates", whatever the stage
            // was named, and stampStage records that name on the same row.
            if ("gates".equals(step.get("step"))) return true;
            if (step.get("stage") != null && passed.contains(String.valueOf(step.get("stage")))) {
                return true;
            }
        }
        return false;
    }

    private void finished(Workflow.Stage stage) {
        completed.add(stage.name());
        staleAfterFix.remove(stage.name());
        summary.put("completed_stages", List.copyOf(completed));
        summary.put("stages_judging_an_earlier_candidate", List.copyOf(staleAfterFix));
    }

    private void candidateAboutToChange() {
        readersThisCandidate.clear();
        for (Workflow.Stage stage : workflow.stages()) {
            if (stage.kind() != Workflow.Kind.ROLE || stage.onFindings() == null) continue;
            if (!completed.remove(stage.name())) continue;
            staleAfterFix.add(stage.name());
            reviews.removeCoverage(stage.name());
        }
        summary.put("completed_stages", List.copyOf(completed));
        summary.put("stages_judging_an_earlier_candidate", List.copyOf(staleAfterFix));
        reviews.publishCoverage();
    }

    private void fixRound(Workflow.Stage stage, int index, String context) throws Exception {
        repairGuard.requireReserve(stage, index);
        repairGuard.requireJudgesRemain(stage, index);
        attempt++;
        candidateAboutToChange();
        progress.announceRepair(stage, attempt, fixRoundsUsed());
        String beforeRepair = baseline.fingerprint();
        Path file = RepairBrief.writeContext(ledger, attempt, stage.contextKind(),
                briefings.repairPackage(stage, attempt, context));
        String role = stage.fixWith();
        Workflow.Stage writerStage = writerStageOf(role);
        budget.dispatching(writerStage == null ? stage.name() + "/fix" : writerStage.name());
        RoleRunner.Outcome fix = progress.repair(stage, attempt,
                () -> roles.atStage(stage.name() + "/fix").run(loaded, user, role,
                        StageIds.stepRunId(runId, role, attempt), null, file, false));
        StepRecord.record(steps, budget, role, attempt, fix);
        steps.getLast().put("fix_for", stage.name());
        steps.getLast().put("fix_round", (long) attempt);
        stampFingerprint();
        if (writerStage != null) stampRouting(writerStage);
        candidateWriters.recordWriterOutcome(fix);
        if (!fix.ok()) {
            requireDeadlineNotTheCause(fix);
            // A contract the fix rewrote is the writer's doing, even when the account also
            // names a host-desktop failure. Checked first so that stop cannot hide it.
            baseline.requireUnchangedContract(loaded);
            stopIfOnlyTheDesktopFailed(stage, fix);
            throw new StopException(RunFailurePolicy.reasonFor(fix, "fix_attempt_failed"));
        }
        reviews.recordRepairReceipt(fix, attempt, beforeRepair);
        baseline.requireUnchangedContract(loaded);
        recheckEarlierStages(index);
    }

    private void recheckEarlierStages(int index) throws Exception {
        for (Workflow.Stage earlier : workflow.recheckBefore(index)) {
            if (plan.skipReason(earlier) != null) continue;
            // The same rule as the first pass: after a fix (and perhaps a writer failover),
            // a second opinion with no independent reader left is skipped, not dispatched
            // into an Unresolvable that would fail the run as reviewer_failed.
            String secondOpinion = secondOpinionSkipReason(earlier);
            if (secondOpinion != null) {
                progress.line("      " + RunNarration.pad(earlier.name(), 10) + "skipped on recheck: "
                        + secondOpinion);
                Map<String, Object> row = Map.of("stage", earlier.name(), "reason", secondOpinion);
                if (!skipped.contains(row)) skipped.add(row);
                summary.put("skipped_stages", List.copyOf(skipped));
                staleAfterFix.remove(earlier.name());
                summary.put("stages_judging_an_earlier_candidate", List.copyOf(staleAfterFix));
                continue;
            }
            StageOutcome rechecked = execute(earlier);
            if (rechecked.failed()) {
                throw new StopException(earlier.kind() == Workflow.Kind.MACHINE_GATES
                        ? "gates_not_satisfied_after_fix" : terminalReason(earlier, rechecked));
            }
            if (earlier.kind() == Workflow.Kind.ROLE && earlier.onFindings() != null
                    && rechecked instanceof StageOutcome.Role verdict
                    && reviews.recordFindings(earlier, verdict.outcome(), attempt, staleAfterFix,
                            escalation::recordBlockingReview) > 0) {
                progress.line("      the fix broke a verdict " + earlier.name()
                        + " had already given; stopping rather than repairing recursively");
                throw new StopException(earlier.findingsReason());
            }
            finished(earlier);
        }
    }

    private StageOutcome execute(Workflow.Stage stage) throws Exception {
        progress.announce(stage, attempt);
        long started = System.nanoTime();
        int previousStepCount = steps.size();
        StageOutcome outcome = progress.dispatch(stage, attempt, () -> dispatch(stage));
        long millis = (System.nanoTime() - started) / 1_000_000L;
        evidence.stampStage(stage, previousStepCount);
        progress.finished(stage, outcome, millis);
        return outcome;
    }

    private StageOutcome dispatch(Workflow.Stage stage) throws Exception {
        return switch (stage.kind()) {
            case MACHINE_GATES -> checks.machineGates(stage, attempt);
            case VISUAL_HARNESS -> checks.browserHarness(stage, attempt);
            case ROLE -> runRole(stage);
        };
    }

    private Path contextFor(Workflow.Stage stage) throws Exception {
        Path rejection = writerContinuation.contextFor(stage.role());
        if (rejection != null) return rejection;
        if (stage.onFindings() == null) return null;
        String pack = briefings.reviewerPackage(stage);
        if (pack == null) return null;
        String kind = stage.contextKind();
        if (workflow.stagesFor(stage.role()).size() > 1) {
            kind += "-stage-" + (workflow.stages().indexOf(stage) + 1);
        }
        return RepairBrief.writeContext(ledger, attempt, kind + "-recheck", pack);
    }

    private StageOutcome runRole(Workflow.Stage stage) throws Exception {
        roles.atStage(stage.name());
        String role = stage.role();
        // An authorized failover still dispatches the profile the person chose (a pinned
        // profile resolves without this set), but if that one fails too, the next hop must
        // not land on a profile that already read this candidate.
        boolean laterOpinion = "reviewer".equals(role)
                && workflow.stagesFor(role).size() > 1
                && workflow.rotationPositionOf(stage) > 0
                && (!roles.pinnedForRouting(stage.name(), role)
                        || roles.hasAuthorizedFailover(stage.name(), role));
        roles.excludingPriorReaders(laterOpinion ? readersThisCandidate : Set.of());
        try {
            return runRoleBody(stage);
        } finally {
            roles.excludingPriorReaders(Set.of());
        }
    }

    private StageOutcome runRoleBody(Workflow.Stage stage) throws Exception {
        String role = stage.role();
        Map<String, Object> kept = dryRun ? null : keptWriterTree(stage, role);
        if (kept != null) {
            budget.forgo(stage.name());
            forgoSubtasks(stage);
            steps.add(kept);
            summary.put("writer_kept_from", carried.fromRunId());
            progress.line("      " + RunNarration.pad(stage.name(), 10) + "kept the writer's tree from "
                    + carried.fromRunId() + " (advance-to-gates); not dispatched");
            return StageOutcome.Reused.INSTANCE;
        }
        Map<String, Object> standing = takeReusableVerdict(stage, role);
        if (standing != null) {
            // A reused verdict is not a dispatch: neither the stage's own bound nor its later
            // subtasks are owed. Its earlier spend is already in the inherited chain, so
            // leaving the bound reserved counted the stage twice under a strict cap and
            // stopped valid continuations as budget_exhausted (round-3 follow-up to #67).
            budget.forgo(stage.name());
            forgoSubtasks(stage);
            consumeReusableVerdict(stage, role, standing);
            return StageOutcome.Reused.INSTANCE;
        }
        RoleResolver.Writers avoid = "implementer".equals(role)
                ? RoleResolver.Writers.NONE : candidateWriters.readersAvoid();
        budget.dispatching(stage.name());
        boolean visualReview = "visual_qa".equals(role);
        StageOutcome.Role result;
        Path continuationContext = "implementer".equals(role) && attempt == 0 && !dryRun
                && !task.subtasks().isEmpty() ? contextFor(stage) : null;
        boolean splitDispatch = "implementer".equals(role) && attempt == 0 && !dryRun
                && !task.subtasks().isEmpty() && continuationContext == null;
        // A single dispatch of a split stage (a continuation, a fix round) does not owe the
        // later subtasks a strict cap reserved for the first pass.
        if ("implementer".equals(role) && !splitDispatch && !dryRun) forgoSubtasks(stage);
        if (visualReview) {
            result = new StageOutcome.Role(checks.visualReview(stage, attempt, roles, avoid, budget));
        } else if (splitDispatch) {
            result = runSubtasks(stage, avoid);
        } else {
            String evidenceRunId = StageIds.stageRunId(runId, workflow, stage, attempt);
            // contextFor hands a continuation note out once; the subtasks check above may
            // already have taken it, so reuse that instead of asking twice.
            Path context = continuationContext != null ? continuationContext
                    : "implementer".equals(role) && attempt == 0 && auditContext != null
                    ? auditContext : contextFor(stage);
            result = new StageOutcome.Role(roles.run(loaded, user, role, evidenceRunId,
                    avoid, context, List.of(), dryRun, workflow.rotationPositionOf(stage)));
            RoleRunner.Outcome outcome = result.outcome();
            StepRecord.record(steps, budget, role, attempt, outcome, stage.name());
            if (StageIds.isDedicated(runId, evidenceRunId) && outcome.report() != null) {
                steps.getLast().put("evidence_dir", evidenceRunId);
                steps.getLast().put("report", outcome.report().toString());
            }
        }
        stampRouting(stage);
        if (dryRun) {
            if (result.failed()) previewStop(stage, result);
            return visualReview ? StageOutcome.Preview.INSTANCE : result;
        }
        candidateWriters.recordWriterOutcome(result.outcome());
        recordReader(stage, result.outcome());
        stampFingerprint();
        baseline.requireUnchangedContract(loaded);
        return result;
    }

    /**
     * #27: a goal split into subtasks is implemented one dispatch per subtask, in
     * {@code depends_on} order, over the same worktree, each with its own turn budget and a
     * brief that says which step this is and what is already done. Gates and readers then
     * judge the whole candidate once. A failed subtask stops the chain there and is handled
     * like any failed implementer stage (a fix round when the stage allows one).
     */
    private StageOutcome.Role runSubtasks(Workflow.Stage stage, RoleResolver.Writers avoid) throws Exception {
        List<dev.oseer.config.TaskSpec.Subtask> plan = task.subtasks();
        List<String> finishedIds = new ArrayList<>();
        StageOutcome.Role last = null;
        for (int index = 0; index < plan.size(); index++) {
            dev.oseer.config.TaskSpec.Subtask subtask = plan.get(index);
            budget.dispatching(index == 0 ? stage.name() : WorkflowAdmission.subtaskStage(stage, index + 1));
            String evidenceRunId = StageIds.subtaskRunId(runId, index + 1, attempt);
            Path context = RepairBrief.writeContext(ledger, attempt, "subtask-" + (index + 1),
                    BriefingComposer.subtaskPackage(task, plan, index));
            progress.line("      subtask " + (index + 1) + "/" + plan.size() + " " + subtask.id());
            last = new StageOutcome.Role(roles.run(loaded, user, stage.role(), evidenceRunId,
                    avoid, context, List.of(), false, workflow.rotationPositionOf(stage)));
            RoleRunner.Outcome outcome = last.outcome();
            StepRecord.record(steps, budget, stage.role(), attempt, outcome, stage.name());
            Map<String, Object> row = steps.getLast();
            row.put("subtask", subtask.id());
            row.put("subtask_index", (long) (index + 1));
            row.put("subtasks_total", (long) plan.size());
            row.put("evidence_dir", evidenceRunId);
            if (outcome.report() != null) row.put("report", outcome.report().toString());
            if (index < plan.size() - 1) {
                // The last one is recorded by the caller, like a single dispatch.
                candidateWriters.recordWriterOutcome(outcome);
                stampFingerprint();
                baseline.requireUnchangedContract(loaded);
            }
            if (!outcome.ok()) break;
            finishedIds.add(subtask.id());
        }
        // A failed subtask ends the chain: the ones after it are not dispatched, nor owed.
        forgoSubtasks(stage);
        summary.put("subtasks_completed", List.copyOf(finishedIds));
        summary.put("subtasks_total", (long) plan.size());
        return last;
    }

    private void forgoSubtasks(Workflow.Stage stage) {
        for (int number = 2; number <= task.subtasks().size(); number++) {
            budget.forgo(WorkflowAdmission.subtaskStage(stage, number));
        }
    }

    /**
     * #31, {@code mode: review-fix}: the first reviewer stage reads the branch as it stands,
     * before anybody writes, and its findings become the implementer's first brief. The
     * readers that later judge the fix are the workflow's own, unchanged. An audit with
     * nothing to repair stops before a writer is paid ({@code audit_found_nothing}); a
     * continuation does not audit again, because the run it continues already did.
     */
    private Path audit() throws Exception {
        Workflow.Stage reader = null;
        for (Workflow.Stage stage : workflow.stages()) {
            if (stage.kind() == Workflow.Kind.ROLE && "reviewer".equals(stage.role())
                    && plan.skipReason(stage) == null) {
                reader = stage;
                break;
            }
        }
        if (reader == null) throw new StopException("audit_reader_unavailable");
        if (carried != null && carried.fromRunId() != null) {
            // The run this continues already audited; its reserved bound is not owed again.
            budget.forgo(WorkflowAdmission.AUDIT_STAGE);
            return null;
        }
        progress.line("[audit] " + RunNarration.pad(reader.name(), 10)
                + "reads the existing branch before anybody writes");
        if (dryRun) return null;
        // Routed as the reader stage it borrows, so a --use/--effort/--host or task use:
        // overlay on that stage applies, and budgeted under its own key, so the reader's
        // later judgement of the fix is still owed under a strict cap.
        roles.atStage(reader.name());
        budget.dispatching(WorkflowAdmission.AUDIT_STAGE);
        String evidenceRunId = StageIds.stepRunId(runId, "audit", 0);
        RoleRunner.Outcome outcome = roles.run(loaded, user, reader.role(), evidenceRunId,
                candidateWriters.readersAvoid(), null, List.of(), false, workflow.rotationPositionOf(reader));
        StepRecord.record(steps, budget, reader.role(), 0, outcome, "audit");
        Map<String, Object> row = steps.getLast();
        row.put("audit", true);
        row.put("evidence_dir", evidenceRunId);
        if (outcome.report() != null) row.put("report", outcome.report().toString());
        stampFingerprint();
        baseline.requireUnchangedContract(loaded);
        if (!outcome.ok()) throw new StopException(RunFailurePolicy.reasonFor(outcome, "reviewer_failed"));
        RepairBrief.Audit audited = RepairBrief.auditContext(loaded.root(), outcome, reviews.repairSeverities(),
                task.manualVerification(), task.acceptanceEvidence().recordsRealAcceptance());
        String brief = audited.brief();
        long findings = audited.findings();
        summary.put("audit_findings", findings);
        if (findings == 0) {
            progress.line("      the audit found nothing to repair; no writer is dispatched");
            throw new StopException("audit_found_nothing");
        }
        return RepairBrief.writeContext(ledger, 0, "audit",
                "# Audit of the existing branch\n\nAn independent reader reviewed this branch as it "
                        + "stands, before any change in this run. Repair what it found.\n\n" + brief);
    }

    private void recordReader(Workflow.Stage stage, RoleRunner.Outcome outcome) {
        if (outcome == null || outcome.profile() == null) return;
        if (!"reviewer".equals(stage.role()) || workflow.stagesFor(stage.role()).size() < 2) return;
        readersThisCandidate.add(outcome.profile());
    }

    /**
     * A later reviewer stage is not a second opinion if it would be the same profile
     * that already judged this candidate. Skip it rather than label a repeat as rotation.
     * A pin still runs: the operator named the profile.
     */
    private String secondOpinionSkipReason(Workflow.Stage stage) {
        if (stage.kind() != Workflow.Kind.ROLE || !"reviewer".equals(stage.role())) return null;
        if (workflow.stagesFor(stage.role()).size() < 2) return null;
        if (workflow.rotationPositionOf(stage) <= 0) return null;
        if (readersThisCandidate.isEmpty()) return null;
        if (roles.pinnedForRouting(stage.name(), stage.role())) return null;
        if (roles.hasAuthorizedFailover(stage.name(), stage.role())) return null;
        RoleResolver.Writers avoid = "implementer".equals(stage.role())
                ? RoleResolver.Writers.NONE : candidateWriters.readersAvoid();
        roles.excludingPriorReaders(readersThisCandidate);
        try {
            if (roles.canFill(user, stage.name(), stage.role(), avoid,
                    workflow.rotationPositionOf(stage))) {
                return null;
            }
            return "second_opinion_unavailable";
        } finally {
            roles.excludingPriorReaders(Set.of());
        }
    }

    private Map<String, Object> takeReusableVerdict(Workflow.Stage stage, String role) {
        if (attempt != 0) return null;
        Map<String, Object> standing = evidence.takeReusable(stage.name());
        if (standing == null && workflow.stagesFor(role).size() == 1) {
            standing = evidence.takeReusable(role);
        }
        if (standing == null) return null;
        Object judged = standing.get("candidate_fingerprint");
        String now = baseline.fingerprint();
        if (!(judged instanceof String stamped) || now == null || !stamped.equals(now)) {
            reuseDeclinedAtConsumption(stage, judged instanceof String was ? was : null, now);
            return null;
        }
        return standing;
    }

    private void consumeReusableVerdict(Workflow.Stage stage, String role,
                                        Map<String, Object> standing) {
        Map<String, Object> entry = new LinkedHashMap<>(standing);
        entry.put("reused_from", carried.fromRunId());
        entry.put("attempt", (long) attempt);
        steps.add(entry);
        if ("implementer".equals(role)) candidateWriters.recordReusedWriter(standing);
        else if ("reviewer".equals(role) && standing.get("profile") instanceof String profile) {
            if (workflow.stagesFor(role).size() > 1) readersThisCandidate.add(profile);
        }
        reusedStages.add(stage.name());
        summary.put("reused_judgements", Map.of("from", carried.fromRunId(),
                "stages", List.copyOf(reusedStages)));
        reviews.carryCoverage(stage, standing);
        progress.line("      reused from " + carried.fromRunId() + ": "
                + standing.get("profile") + (standing.get("fix_for") != null
                    ? " already produced this exact tree in a fix round for "
                        + standing.get("fix_for")
                    : " already passed this exact tree"));
    }

    private void previewStop(Workflow.Stage stage, StageOutcome.Role result) {
        if (summary.get("would_stop") != null) return;
        summary.put("would_stop", terminalReason(stage, result));
        RoleRunner.Outcome outcome = result.outcome();
        StringBuilder why = new StringBuilder("stage " + stage.name() + ": " + outcome.code());
        if (outcome.rejected() != null && !outcome.rejected().isEmpty()) {
            why.append(", refused profiles ").append(outcome.rejected());
        }
        Object message = outcome.details() == null ? null : outcome.details().get("message");
        if (message != null) why.append(". ").append(message);
        summary.put("resolution", why.toString());
    }

    private Workflow.Stage writerStageOf(String role) {
        for (Workflow.Stage stage : workflow.stages()) {
            if (stage.kind() == Workflow.Kind.ROLE && role.equals(stage.role())) return stage;
        }
        return null;
    }

    private void stampFingerprint() {
        if (steps.isEmpty()) return;
        steps.getLast().put("candidate_fingerprint", baseline.fingerprint());
    }

    private void stampRouting(Workflow.Stage stage) {
        if (steps.isEmpty()) return;
        Map<String, Object> row = steps.getLast();
        if (!(row.get("role_contract") instanceof Map<?, ?> recorded)) return;
        Map<String, Object> contract = Maps.copyMap(recorded);
        contract.putAll(RoleContract.routingOf(stage));
        row.put("role_contract", contract);
    }

    private void reuseDeclinedAtConsumption(Workflow.Stage stage, String judged, String now) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("stage", stage.name());
        row.put("judged_fingerprint", judged);
        row.put("current_fingerprint", now);
        row.put("reason", judged == null
                ? "the carried verdict recorded no candidate fingerprint"
                : "the tree changed after the pool was built, so this verdict is about "
                        + "another candidate");
        List<Map<String, Object>> declines = new ArrayList<>(
                Maps.mapListOf(summary.get("reuse_declined_at_consumption")));
        declines.add(row);
        summary.put("reuse_declined_at_consumption", declines);
        progress.line("note  the verdict carried for stage '" + stage.name() + "' judged a "
                + "tree this resume has since changed; re-running it rather than believing it");
    }

    private void requireDeadlineNotTheCause(RoleRunner.Outcome role) {
        if (!RunFailurePolicy.timedOutUnderDeadline(role.code(), role.details())) return;
        throw new RunBudget.ExceededException("max_elapsed_minutes", "max_elapsed_minutes of "
                + (budget.maxElapsedSeconds() / 60) + " reached: a " + role.profile()
                + " call was cut to the " + role.details().get("wall_clock_minutes")
                + " minute(s) the chain had left, and used them"
                + ("role_orca_timeout".equals(role.code())
                    ? "; its Orca worker must be settled before a continuation dispatches, "
                      + "and Orca's own lifecycle check refuses one until it is"
                    : ""));
    }

    private String terminalReason(Workflow.Stage stage, StageOutcome outcome) {
        return switch (outcome) {
            case StageOutcome.Reused ignored -> stage.failureReason();
            case StageOutcome.Preview ignored -> stage.failureReason();
            case StageOutcome.Visual visual -> visual.outcome().code();
            case StageOutcome.Role wrapped -> {
                RoleRunner.Outcome role = wrapped.outcome();
                requireDeadlineNotTheCause(role);
                if ("role_unresolved".equals(role.code())
                        && role.rejected() != null && !role.rejected().isEmpty()
                        && role.rejected().values().stream().allMatch(RoleResolver::isIndependenceReason)) {
                    Map<String, Object> gap = new LinkedHashMap<>();
                    gap.put("role", stage.role());
                    gap.put("needed_for", stage.name());
                    gap.put("rejected_profiles", role.rejected());
                    gap.put("writer_vendors", candidateWriters.vendors());
                    summary.put("unavailable_role", gap);
                    summary.putIfAbsent("resolution", "no profile can read this candidate as '"
                            + stage.name() + "' requires: " + role.rejected() + ". Every vendor that "
                            + "could fill the role wrote into the candidate (" + candidateWriters.vendorNames()
                            + "), or the task does not admit the same-vendor peer the policy declares. "
                            + "Add a reader from another vendor, or set review_assurance: same_vendor_peer "
                            + "on the task if that weaker check is acceptable for it.");
                    yield "independent_review_unavailable";
                }
                yield RunFailurePolicy.reasonFor(role, stage.failureReason());
            }
            case StageOutcome.Gate wrapped -> {
                var gate = wrapped.outcome();
                if ("contract_mutated".equals(gate.code())) yield "contract_mutated";
                if ("gate_environment_error".equals(gate.code())) {
                    GateStage.recordEnvironmentError(summary, gate);
                    yield "gate_environment_error";
                }
                yield stage.failureReason();
            }
        };
    }

    private String failureContext(Workflow.Stage stage, StageOutcome outcome) throws Exception {
        return switch (outcome) {
            case StageOutcome.Reused ignored -> "# " + stage.name() + " failed\n";
            case StageOutcome.Preview ignored -> "# " + stage.name() + " failed\n";
            case StageOutcome.Gate gate -> RepairBrief.gateContext(gate.outcome());
            case StageOutcome.Visual visual -> RepairBrief.visualContext(visual.outcome());
            case StageOutcome.Role role -> RepairBrief.reviewContext(loaded.root(), role.outcome(),
                    reviews.repairSeverities(), task.manualVerification(),
                    task.acceptanceEvidence().recordsRealAcceptance());
        };
    }
}
