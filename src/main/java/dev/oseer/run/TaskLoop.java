package dev.oseer.run;

import dev.oseer.approval.ApprovalStore;
import dev.oseer.config.ConfigLoader;
import dev.oseer.config.OverseerTree;
import dev.oseer.config.RunOverride;
import dev.oseer.config.TaskSpec;
import dev.oseer.config.UserConfig;
import dev.oseer.config.Workflow;
import dev.oseer.core.Maps;
import dev.oseer.core.OseerLog;
import dev.oseer.core.Platform;
import dev.oseer.core.Preconditions;
import dev.oseer.execution.Executors;
import dev.oseer.execution.WorktreeLease;
import dev.oseer.execution.orca.OrcaLifecycle;
import dev.oseer.gate.GateRunner;
import dev.oseer.gate.VisualQaRunner;
import dev.oseer.git.GitRepository;
import dev.oseer.json.Json;
import dev.oseer.ledger.ComparisonConditions;
import dev.oseer.ledger.EvidenceLedger;
import dev.oseer.ledger.Findings;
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
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

import static dev.oseer.run.WorkflowAdmission.selectableProfiles;
import static dev.oseer.run.WorkflowAdmission.skipReason;
import static dev.oseer.run.WorkflowPreview.budgetPreview;
import static dev.oseer.run.WorkflowPreview.cast;
import static dev.oseer.run.WorkflowPreview.modelSelectionEnabled;

/**
 * The bounded loop. By default:
 *
 *   implement → machine gates → [fix ≤ N] → independent review → [fix ≤ N]
 *             → browser harness → [fix ≤ N] → visual QA role → [fix ≤ N] → stop for a human
 *
 * That chain is the built-in {@link Workflow}, not a hard-coded one: the order of stages and
 * the conditions under which each runs are declared beside the roles they dispatch, in
 * {@code ~/.oseer/policy.yaml}. This class orchestrates the run lifecycle across focused
 * phase collaborators:
 * <ul>
 *   <li>{@link LoopPreflight} — deterministic pre-dispatch admission checks</li>
 *   <li>{@link LoopModelRouting} — optional model/effort routing and cast admissibility</li>
 *   <li>{@link LoopReadinessCheck} — profile authentication/model readiness verification</li>
 *   <li>{@link PreAgentGates} — baseline and pre-change reproduction checks</li>
 *   <li>{@link WorkflowEngine} — bounded stage walk and repair escalation</li>
 *   <li>{@link LoopSettlement} — dry-run, human gate, escalation, and interruption settlement</li>
 * </ul>
 */
public final class TaskLoop {

    private static final OseerLog LOG = OseerLog.of(TaskLoop.class);

    public record Outcome(boolean ok, String reason, String nextAction, Path summary,
                          Map<String, Object> summaryReport) {}

    /**
     * The browser step, as a seam. It exists so the loop's routing — when a failing
     * screenshot goes back to the implementer, when the visual role is paid to look — can be
     * tested without a browser.
     */
    @FunctionalInterface
    public interface VisualCheck {
        VisualQaRunner.Outcome run(ConfigLoader.Loaded loaded, String runId) throws Exception;
    }

    /**
     * What {@code oseer do --prepare} already did before this loop started.
     */
    public record Preparation(String mode, boolean runReserved, int roleRuns, double costUsd,
                              int unpriced, boolean includedInPlan,
                              Map<String, Object> estimateAtReservation,
                              Boolean reservationMatchedContract,
                              long tokens, int unmetered) {
        public static final Preparation NONE = new Preparation("off", false, 0, 0, 0, false);

        public Preparation(String mode, boolean runReserved, int roleRuns, double costUsd,
                           int unpriced, boolean includedInPlan,
                           Map<String, Object> estimateAtReservation,
                           Boolean reservationMatchedContract) {
            this(mode, runReserved, roleRuns, costUsd, unpriced, includedInPlan,
                    estimateAtReservation, reservationMatchedContract, 0, 0);
        }

        /** As the six-argument form, carrying the tokens the preparation calls reported. */
        public Preparation(String mode, boolean runReserved, int roleRuns, double costUsd,
                           int unpriced, boolean includedInPlan, long tokens, int unmetered) {
            this(mode, runReserved, roleRuns, costUsd, unpriced, includedInPlan, null, null,
                    tokens, unmetered);
        }

        public Preparation(String mode, boolean runReserved, int roleRuns, double costUsd,
                           int unpriced, boolean includedInPlan) {
            this(mode, runReserved, roleRuns, costUsd, unpriced, includedInPlan, null, null);
        }

        /**
         * Rebuild what {@code oseer do --prepare} recorded on the reservation, so a second
         * process counts the planner the same way the in-process loop does.
         */
        public static Preparation fromReservation(Map<String, Object> reservation) {
            Map<String, Object> map = reservation == null ? Map.of() : reservation;
            String mode = Maps.stringOrDefault(map.get("prepare"), "off");
            int runs = Maps.intOf(map.get("preparation_role_runs"), 0);
            double cost = Maps.doubleOf(map.get("preparation_cost_usd"), 0.0);
            int unpriced = Maps.intOf(map.get("preparation_unpriced"), 0);
            boolean included = false;
            if (map.get("budget_plan") instanceof Map<?, ?> plan) {
                included = String.valueOf(plan.get("paying_stages")).contains("planner");
            }
            Map<String, Object> estimate = Maps.copyMapOrNull(map.get("budget_plan_at_reservation"));
            Boolean matched = map.get("reservation_matched_contract") instanceof Boolean flag
                    ? flag : null;
            long tokens = Maps.longOf(map.get("preparation_tokens"), 0L);
            int unmetered = Maps.intOf(map.get("preparation_unmetered"), 0);
            return new Preparation(mode, true, runs, cost, unpriced, included, estimate, matched,
                    tokens, unmetered);
        }
    }

    /**
     * What a previous run's recorded decision carries into this one.
     */
    public record Continuation(String fromRunId, String rejectionNote, boolean reuseJudgements,
                               boolean rejection, boolean writerKept, boolean sameChain) {
        public static final Continuation NONE = new Continuation(null, null, false, false);

        /** Every continuation except {@code advance-to-gates}: the writer is dispatched as usual. */
        public Continuation(String fromRunId, String rejectionNote, boolean reuseJudgements,
                            boolean rejection) {
            this(fromRunId, rejectionNote, reuseJudgements, rejection, false, false);
        }

        /**
         * {@code advance-to-gates}: the writer's tree from {@code fromRunId} is kept as written
         * and the first pass goes straight to the machine gates and the readers.
         */
        public static Continuation keepingWriter(String fromRunId, String note) {
            return new Continuation(fromRunId, note, false, false, true, false);
        }

        /**
         * A preparation stop answered {@code replan} or {@code proceed}: no verdicts carry and
         * the writer starts afresh, but it is the same work under the same ceilings. Without
         * this, each answer opened a new allowance, and a coordinator answering unattended
         * could spend past {@code max_role_runs} and the dollar cap.
         */
        public static Continuation afterPreparation(String fromRunId, String note) {
            return new Continuation(fromRunId, note, false, false, false, true);
        }

        /** A continuation that is not a rejection. Advance carries a note this way. */
        public Continuation(String fromRunId, String rejectionNote, boolean reuseJudgements) {
            this(fromRunId, rejectionNote, reuseJudgements, false);
        }

        /** A rejection: the note is what the person refused, and the next run is told so. */
        public Continuation(String fromRunId, String rejectionNote) {
            this(fromRunId, rejectionNote, false, true);
        }

        public boolean carriesRejection() {
            return rejection && rejectionNote != null && !rejectionNote.isBlank();
        }

        /** A note the next implementer should read, whether it came from a rejection or an advance. */
        public boolean carriesNote() {
            return rejectionNote != null && !rejectionNote.isBlank();
        }

        public boolean continuesRun() {
            return fromRunId != null && !fromRunId.isBlank();
        }
    }

    /**
     * Immutable loop configuration backing all fluent {@code with*} methods.
     */
    private record Config(
            ProcessRunner processes,
            VisualCheck visualCheck,
            Progress progress,
            Workspace workspace,
            boolean orcaGate,
            Preparation preparation,
            RunOverride override,
            LongSupplier clock,
            LongConsumer sleeper,
            Executors.Factory executors,
            RoleResolver.Availability availability,
            RunReadiness readiness,
            TaskRouting taskRouting,
            Path watchNarration) {

        Config {
            progress = progress == null ? Progress.SILENT : progress;
            workspace = workspace == null ? Workspace.NONE : workspace;
            preparation = preparation == null ? Preparation.NONE : preparation;
            override = override == null ? RunOverride.NONE : override;
            clock = clock == null ? System::nanoTime : clock;
        }
    }

    private final Config config;

    private TaskLoop(Config config) {
        this.config = config;
    }

    public TaskLoop(ProcessRunner processes) {
        this(processes, (VisualCheck) null);
    }

    public TaskLoop(ProcessRunner processes, VisualCheck visualCheck) {
        this(processes, visualCheck, Progress.SILENT);
    }

    public TaskLoop(ProcessRunner processes, VisualCheck visualCheck, Progress progress) {
        this(processes, visualCheck, progress, Workspace.NONE, false);
    }

    public TaskLoop(ProcessRunner processes, VisualCheck visualCheck, Progress progress,
                    Workspace workspace) {
        this(processes, visualCheck, progress, workspace, false);
    }

    public TaskLoop(ProcessRunner processes, VisualCheck visualCheck, Progress progress,
                    Workspace workspace, boolean orcaGate) {
        this(processes, visualCheck, progress, workspace, orcaGate, Preparation.NONE);
    }

    public TaskLoop(ProcessRunner processes, VisualCheck visualCheck, Progress progress,
                    Workspace workspace, boolean orcaGate, Preparation preparation) {
        this(processes, visualCheck, progress, workspace, orcaGate, preparation, RunOverride.NONE);
    }

    public TaskLoop(ProcessRunner processes, VisualCheck visualCheck, Progress progress,
                    Workspace workspace, boolean orcaGate, Preparation preparation,
                    RunOverride override) {
        this(new Config(processes, visualCheck, progress, workspace, orcaGate, preparation,
                override, System::nanoTime, null, null, null, null, null, null));
    }

    public TaskLoop withTaskRouting(TaskRouting next) {
        return new TaskLoop(new Config(config.processes(), config.visualCheck(), config.progress(),
                config.workspace(), config.orcaGate(), config.preparation(), config.override(),
                config.clock(), config.sleeper(), config.executors(), config.availability(),
                config.readiness(), next, config.watchNarration()));
    }

    public TaskLoop withProgress(Progress narration) {
        return new TaskLoop(new Config(config.processes(), config.visualCheck(), narration,
                config.workspace(), config.orcaGate(), config.preparation(), config.override(),
                config.clock(), config.sleeper(), config.executors(), config.availability(),
                config.readiness(), config.taskRouting(), config.watchNarration()));
    }

    public TaskLoop withClock(LongSupplier nanos) {
        return new TaskLoop(new Config(config.processes(), config.visualCheck(), config.progress(),
                config.workspace(), config.orcaGate(), config.preparation(), config.override(),
                nanos, config.sleeper(), config.executors(), config.availability(),
                config.readiness(), config.taskRouting(), config.watchNarration()));
    }

    public TaskLoop withSleeper(LongConsumer next) {
        return new TaskLoop(new Config(config.processes(), config.visualCheck(), config.progress(),
                config.workspace(), config.orcaGate(), config.preparation(), config.override(),
                config.clock(), next, config.executors(), config.availability(),
                config.readiness(), config.taskRouting(), config.watchNarration()));
    }

    public TaskLoop withAvailability(RoleResolver.Availability next) {
        return new TaskLoop(new Config(config.processes(), config.visualCheck(), config.progress(),
                config.workspace(), config.orcaGate(), config.preparation(), config.override(),
                config.clock(), config.sleeper(), config.executors(), next,
                config.readiness(), config.taskRouting(), config.watchNarration()));
    }

    public TaskLoop withReadiness(RunReadiness next) {
        return new TaskLoop(new Config(config.processes(), config.visualCheck(), config.progress(),
                config.workspace(), config.orcaGate(), config.preparation(), config.override(),
                config.clock(), config.sleeper(), config.executors(), config.availability(),
                next, config.taskRouting(), config.watchNarration()));
    }

    public TaskLoop withExecutors(Executors.Factory next) {
        return new TaskLoop(new Config(config.processes(), config.visualCheck(), config.progress(),
                config.workspace(), config.orcaGate(), config.preparation(), config.override(),
                config.clock(), config.sleeper(), next, config.availability(),
                config.readiness(), config.taskRouting(), config.watchNarration()));
    }

    public TaskLoop withWatch(Path narration) {
        return new TaskLoop(new Config(config.processes(), config.visualCheck(), config.progress(),
                config.workspace(), config.orcaGate(), config.preparation(), config.override(),
                config.clock(), config.sleeper(), config.executors(), config.availability(),
                config.readiness(), config.taskRouting(), narration));
    }

    public TaskLoop withWorkspace(Workspace board) {
        return new TaskLoop(new Config(config.processes(), config.visualCheck(), config.progress(),
                Workspace.guarded(board), config.orcaGate(), config.preparation(), config.override(),
                config.clock(), config.sleeper(), config.executors(), config.availability(),
                config.readiness(), config.taskRouting(), config.watchNarration()));
    }

    public TaskLoop withOrcaGate(boolean publish) {
        return new TaskLoop(new Config(config.processes(), config.visualCheck(), config.progress(),
                config.workspace(), publish, config.preparation(), config.override(),
                config.clock(), config.sleeper(), config.executors(), config.availability(),
                config.readiness(), config.taskRouting(), config.watchNarration()));
    }

    public TaskLoop withPreparation(Preparation preparation) {
        return new TaskLoop(new Config(config.processes(), config.visualCheck(), config.progress(),
                config.workspace(), config.orcaGate(), preparation, config.override(),
                config.clock(), config.sleeper(), config.executors(), config.availability(),
                config.readiness(), config.taskRouting(), config.watchNarration()));
    }

    public TaskLoop withOverride(RunOverride next) {
        return new TaskLoop(new Config(config.processes(), config.visualCheck(), config.progress(),
                config.workspace(), config.orcaGate(), config.preparation(), next,
                config.clock(), config.sleeper(), config.executors(), config.availability(),
                config.readiness(), config.taskRouting(), config.watchNarration()));
    }

    public static final String CONTRACT_AMENDMENT = RunFailurePolicy.CONTRACT_AMENDMENT;
    public static final String CONTROLLER_INTERRUPTED = RunFailurePolicy.CONTROLLER_INTERRUPTED;
    public static final String AMENDMENT_RECEIPT = RunChain.AMENDMENT_RECEIPT;

    public static String infrastructureReason(String code) {
        return RunFailurePolicy.infrastructureReason(code);
    }

    public static boolean timedOutUnderDeadline(String roleCode, Map<String, Object> details) {
        return RunFailurePolicy.timedOutUnderDeadline(roleCode, details);
    }

    public static Map<String, Object> chainForPreflightFailure(Path root, String priorRunId,
                                                               boolean inherits, String runId) {
        return RunChain.forPreflightFailure(root, priorRunId, inherits, runId);
    }

    public static boolean isInfrastructureFailure(String roleCode) {
        return RunFailurePolicy.isInfrastructureFailure(roleCode);
    }

    public static boolean isAboutTheWork(String reason) {
        return RunFailurePolicy.isAboutTheWork(reason);
    }

    /** {@link HostDesktopBlock#classify}, for tests outside this package. */
    public static Map<String, Object> hostDesktopBlock(dev.oseer.role.RoleRunner.Outcome outcome,
                                                       Map<String, Object> summary,
                                                       boolean candidatePresent) {
        return HostDesktopBlock.classify(outcome, summary, candidatePresent);
    }

    public static String reasonForContinuation(Map<String, Object> prior) {
        return RunFailurePolicy.reasonForContinuation(prior);
    }

    public static boolean roleFailureRequiresOperator(String code) {
        return RunFailurePolicy.roleFailureRequiresOperator(code);
    }

    public static String reasonFor(RoleRunner.Outcome step, String genericReason) {
        return RunFailurePolicy.reasonFor(step, genericReason);
    }

    static String vendorCallFailed(Map<String, Object> summary) {
        return SafeNextStep.vendorCallFailed(summary);
    }

    /**
     * The run whose contract gaps were already offered to the planner in the chain that ends
     * at {@code priorRunId}, or null when none were.
     */
    public static String amendmentOffered(Path root, String priorRunId) {
        Path dir = root.resolve(".oseer/runs").resolve(priorRunId);
        try {
            Path file = dir.resolve("task-run.json");
            if (Files.isRegularFile(file)) {
                Map<String, Object> prior = Json.parseObject(Files.readString(file));
                if (prior.get("contract_amended_from") instanceof String earlier && !earlier.isBlank()) {
                    return earlier;
                }
                if (CONTRACT_AMENDMENT.equals(prior.get("reason"))) return priorRunId;
            }
        } catch (Exception unreadable) {
            LOG.debug("Ignoring unreadable prior summary when checking contract amendment for " + priorRunId,
                    unreadable);
        }
        return Files.isRegularFile(dir.resolve(AMENDMENT_RECEIPT)) ? priorRunId : null;
    }

    static List<Map<String, Object>> contractGapsToPlan(UserConfig user, Map<String, Object> summary) {
        if (user == null || user.policy() == null || !"plan".equals(user.policy().contractGaps())) {
            return List.of();
        }
        if (!user.policy().roles().containsKey("planner")) return List.of();
        if (summary.get("contract_amended_from") != null) return List.of();
        List<Map<String, Object>> gaps = new ArrayList<>();
        for (Map<String, Object> finding : Findings.openByStage(summary)) {
            if ("contract_gap".equals(finding.get("category"))) gaps.add(finding);
        }
        return gaps;
    }

    public Outcome run(ConfigLoader.Loaded loaded, UserConfig user, String runId, boolean dryRun)
            throws Exception {
        return run(loaded, user, runId, dryRun, Map.of());
    }

    public Outcome run(ConfigLoader.Loaded loaded, UserConfig user, String runId, boolean dryRun,
                       Map<String, String> authorizedFailover) throws Exception {
        return run(loaded, user, runId, dryRun, authorizedFailover, Continuation.NONE);
    }

    @SuppressWarnings("try")
    public Outcome run(ConfigLoader.Loaded loaded, UserConfig user, String runId, boolean dryRun,
                       Map<String, String> authorizedFailover, Continuation carried) throws Exception {
        Preconditions.requireNonNull(loaded, "loaded");
        Preconditions.requireNonNull(user, "user");
        Preconditions.requireNonBlank(runId, "runId");
        Map<String, String> failover = authorizedFailover == null ? Map.of() : authorizedFailover;
        Continuation continuation = carried == null ? Continuation.NONE : carried;
        try (var execution = dryRun ? WorktreeLease.preview()
                     : WorktreeLease.acquire(loaded.root(), runId)) {
            if (!dryRun) settleFinishedOrcaWorkers(loaded.root(), user, config.processes(), config.orcaGate());
            if (!dryRun && user.profiles().values().stream().noneMatch(p -> "orca".equals(p.runner()))) {
                WorktreeLease.requireLocalDispatch(loaded.root());
            }
            return runOwned(loaded, user, runId, dryRun, failover, continuation);
        }
    }

    /**
     * Close what Orca already reports finished before anything checks the worktree fence. Only
     * under the execution lease; a worker still running, or one Orca cannot account for, stays
     * fenced. Every entry point that fences (a Build, a Plan, a replan) asks this first: an old
     * `active` record blocked even the preview of a new run on a settled dispatch.
     */
    public static void settleFinishedOrcaWorkers(Path root, UserConfig user, ProcessRunner processes, boolean orcaGate) {
        if (!orcaGate || user == null || user.profiles().values().stream().noneMatch(p -> "orca".equals(p.runner()))) return;
        if (!Files.isDirectory(root.resolve(".oseer/runs"))) return;
        dev.oseer.execution.orca.OrcaRecovery.settleRecorded(root, new dev.oseer.execution.orca.OrcaClient(processes));
    }

    private Outcome runOwned(ConfigLoader.Loaded loaded, UserConfig user, String runId, boolean dryRun,
                             Map<String, String> authorizedFailover, Continuation carried) throws Exception {
        Path root = loaded.root();
        // A gate killed in an earlier run can have left sources read-only; the writer needs them.
        // A dry run holds no lease, and the marker may be a live gate's.
        if (!dryRun) dev.oseer.gate.GateRunner.recoverReadOnly(root);
        TaskSpec.ResolvedTask task = loaded.resolved();
        Progress progress = config.progress();
        Workspace workspace = config.workspace();
        LoopSettlement settlement = new LoopSettlement(config.processes(), progress, workspace, config.orcaGate());

        EvidenceLedger ledger = new EvidenceLedger(root, runId, user.home());
        if (carried.continuesRun()) {
            ledger.bindParent(EvidenceLedger.runInstanceIdOf(root, carried.fromRunId()));
        }
        Preparation prior = claimOrReserveRun(ledger, task);
        if (!dryRun) {
            attachRunHandles(root, runId, carried, workspace);
        }

        GitRepository git = new GitRepository(root, config.processes());
        String diffBaseCommit = git.mergeBase(task.baseRef());
        Map<String, String> configSnapshot = OverseerTree.snapshot(root, runId, loaded.taskFile());
        String contractHash = OverseerTree.digest(configSnapshot);

        RunBudget budget = new RunBudget(task.budget().maxRoleRuns(), task.budget().enforcedMaxCostUsd(),
                task.budget().maxElapsedMinutes(), task.budget().maxTokens(), config.clock());
        budget.alreadySpent(prior.roleRuns(), prior.costUsd(), prior.unpriced(),
                prior.tokens(), prior.unmetered());
        // advance-to-gates reuses no verdicts but continues the same work on the same tree: what
        // the chain already spent counts, or a writer that used the last call is followed by
        // reviewers on a fresh allowance.
        if (carried.continuesRun() && (carried.reuseJudgements() || carried.writerKept() || carried.sameChain())) {
            budget.inherit(RunChain.after(root, carried.fromRunId()));
        }

        RoleRunner roles = buildRoleRunner(diffBaseCommit, runId, authorizedFailover, budget);
        applyConfirmedFailover(root, carried, authorizedFailover, roles);

        // A continuation that does not plan again has no prepare or plan-review stage. The
        // run it continues may have pinned them on the board, and carrying those pins made
        // every retry or advance of such a run stop as run_override_invalid (live 2026-12-12).
        Set<String> unplanned = new java.util.LinkedHashSet<>(dev.oseer.run.Preparation.BOOTSTRAP_STAGES);
        unplanned.removeAll(dev.oseer.run.Preparation.bootstrapStagesFor(user, prior));
        RunOverride inheritedSelection = carried.continuesRun()
                ? LoopModelRouting.priorModelSelection(root, carried.fromRunId(), user).withoutStages(unplanned)
                : RunOverride.NONE;
        RunOverride overlay = inheritedSelection
                .merged(loaded.task().use())
                .merged(carried.continuesRun()
                        ? priorOverride(root, carried.fromRunId()).withoutStages(unplanned) : RunOverride.NONE)
                .merged(handedOver(root, runId))
                .merged(config.override());
        GateRunner gates = new GateRunner(config.processes()).withHome(user.home());

        Workflow workflow = user.policy() != null ? user.policy().workflow() : Workflow.builtIn();
        if (task.visualQa().agentEvidence()) workflow = workflow.forAgentEvidence();
        overlay = overlay.withWriterFixes(workflow);
        overlay.pin(roles);
        roles.overlay(overlay);

        boolean reviewByRisk = user.policy() != null && user.policy().reviewRequired(task.risk());
        CallPlan callPlan = planFor(workflow, user, task,
                prior.includedInPlan() ? dev.oseer.run.Preparation.payingStages(user) : List.of());

        List<Map<String, Object>> steps = new ArrayList<>();
        Map<String, Object> summary = initializeSummary(root, loaded, user, task, workflow, runId,
                dryRun, prior, carried, diffBaseCommit, configSnapshot, contractHash,
                overlay, authorizedFailover, reviewByRisk, callPlan, budget, steps);

        // advance-to-gates keeps one tree. The whole binding is compared here, before
        // preflight, model checks, readiness, the baseline or any vendor work, including
        // when the writer stage itself will be skipped. Consuming the authorization checks again.
        if (!dryRun && carried.writerKept()) {
            String fingerprint;
            try {
                fingerprint = git.sourceFingerprint(diffBaseCommit);
            } catch (Exception unreadable) {
                fingerprint = null;
            }
            if (fingerprint != null) summary.put("candidate_fingerprint", fingerprint);
            String refused = KeptWriterTree.refusal(root, carried, summary, fingerprint,
                    workflow, user, task);
            if (refused != null) {
                summary.put("kept_writer_tree", Map.of("from_run", String.valueOf(carried.fromRunId()),
                        "refused", refused));
                return settlement.stop(ledger, summary, "kept_writer_tree_changed", steps, 0, budget);
            }
        }

        boolean routingAvailable = config.taskRouting() != null
                && !task.budget().strictCostCap() && modelSelectionEnabled(user);
        boolean selectModels = !dryRun && routingAvailable;
        Optional<String> preflightStop = LoopPreflight.check(config.processes(), git, loaded, user,
                workflow, task, diffBaseCommit, reviewByRisk, dryRun, selectModels, routingAvailable, roles, overlay,
                dev.oseer.run.Preparation.bootstrapStagesFor(user, prior),
                authorizedFailover, budget, progress, summary);
        if (preflightStop.isPresent()) {
            return settlement.stop(ledger, summary, preflightStop.get(), steps, 0, budget);
        }

        String candidateFingerprint = git.sourceFingerprint(diffBaseCommit);
        summary.put("candidate_fingerprint", candidateFingerprint);
        List<Map<String, Object>> currentCast = cast(root, workflow, user, task, reviewByRisk, roles, overlay,
                routingAvailable);
        summary.put("cast", currentCast);

        List<Map<String, Object>> effortWarnings = List.of();
        if (!dryRun && config.taskRouting() != null) {
            LoopModelRouting.Result routing = LoopModelRouting.apply(root, user, workflow, task,
                    reviewByRisk, selectModels, config.taskRouting(), config.readiness(), roles,
                    overlay, inheritedSelection, carried, currentCast, ledger, progress, summary);
            overlay = routing.overlay();
            currentCast = routing.cast();
            effortWarnings = routing.effortWarnings();
            if (routing.stopReason() != null) {
                return settlement.stop(ledger, summary, routing.stopReason(), steps, 0, budget);
            }
        }

        ContinuationEvidence evidence = new ContinuationEvidence(root, progress);
        Map<String, Map<String, Object>> reusable = carried.reuseJudgements()
                ? evidence.judgements(carried.fromRunId(), contractHash,
                        String.valueOf(summary.get("acceptance_sha256")), candidateFingerprint,
                        workflow, user, summary, overlay, authorizedFailover)
                : Map.of();

        if (!dryRun && config.readiness() != null) {
            boolean ready = LoopReadinessCheck.verify(root, user, workflow, task, reviewByRisk,
                    selectModels, roles, config.readiness(), effortWarnings, ledger, progress, summary);
            if (!ready) {
                return settlement.stop(ledger, summary, "model_check_failed", steps, 0, budget);
            }
        }

        for (Map<String, Object> warning : effortWarnings) {
            progress.line("warn  " + warning.get("message"));
        }
        RunNarration.header(progress, workspace, task, runId, workflow, dryRun, callPlan, budget, currentCast);
        narrateContinuationNote(carried, progress);

        Optional<String> gateStop = PreAgentGates.run(loaded, task, runId, dryRun, carried, evidence,
                contractHash, diffBaseCommit, candidateFingerprint, configSnapshot, git, gates,
                progress, workspace, steps, summary);
        if (gateStop.isPresent()) {
            return settlement.stop(ledger, summary, gateStop.get(), steps, 0, budget);
        }

        WorkflowPlan workflowPlan = new WorkflowPlan(loaded, user, workflow, callPlan, dryRun);
        CandidateBaseline baseline = new CandidateBaseline(git, diffBaseCommit, configSnapshot);
        WorkflowEvidence workflowEvidence = new WorkflowEvidence(ledger, steps, summary, carried, reusable);
        WorkflowChecks checks = new WorkflowChecks(workflowPlan, baseline, workflowEvidence, gates,
                new VisualStage(config.processes(), config.visualCheck()));
        WorkflowEngine engine = new WorkflowEngine(workflowPlan, baseline, workflowEvidence, budget, roles,
                checks, new StageProgress(workflowPlan, progress, workspace));

        Outcome engineFailure = runWorkflowGuarded(loaded, configSnapshot, ledger, summary, steps,
                budget, engine, settlement, dryRun);
        if (engineFailure != null) return engineFailure;

        int attempt = engine.attempt();
        summary.putIfAbsent("skipped_stages", engine.skipped());
        if (!dryRun && !ContractWatch.contractMatches(loaded, configSnapshot)) {
            ContractWatch.recordContractChanges(loaded, configSnapshot, summary);
            return settlement.stop(ledger, summary, "contract_mutated", steps, attempt, budget);
        }

        List<String> stale = finalizeAccounting(summary, steps, budget, runId, task, attempt, dryRun);
        if (dryRun) {
            return settlement.finishDryRun(ledger, summary, task, callPlan);
        }
        return settlement.finishReadyForHuman(root, runId, diffBaseCommit, user, task, callPlan,
                git, ledger, summary, steps, stale, attempt, budget, carried.writerKept());
    }

    private Preparation claimOrReserveRun(EvidenceLedger ledger, TaskSpec.ResolvedTask task) throws Exception {
        Preparation prior = config.preparation();
        Path reservation = ledger.runDirectory().resolve("run.json");
        if (prior.runReserved()) {
            Preparation onDisk = Preparation.fromReservation(ledger.claimPreparedLoop(task.id()));
            return new Preparation(prior.mode(), true, prior.roleRuns(), prior.costUsd(),
                    prior.unpriced(), prior.includedInPlan(), onDisk.estimateAtReservation(),
                    onDisk.reservationMatchedContract(), prior.tokens(), prior.unmetered());
        }
        if (Files.isRegularFile(reservation)) {
            return Preparation.fromReservation(ledger.claimPreparedLoop(task.id()));
        }
        ledger.reserveWorkflowRun(task.id());
        return prior;
    }

    private void attachRunHandles(Path root, String runId, Continuation carried, Workspace workspace) {
        if (carried.continuesRun()) {
            try {
                OrcaLifecycle.inheritRun(root, carried.fromRunId(), runId);
            } catch (Exception notOurProblem) {
                LOG.debug("Skipping Orca run inheritance from " + carried.fromRunId() + " to " + runId,
                        notOurProblem);
            }
        }
        if (config.watchNarration() != null) {
            workspace.watch(config.watchNarration(), runId);
        }
    }

    private RoleRunner buildRoleRunner(String diffBaseCommit, String runId,
                                       Map<String, String> authorizedFailover,
                                       RunBudget budget) {
        RoleRunner.DispatchGate dispatchGate = new RoleRunner.DispatchGate() {
            @Override public void requireDispatch() { budget.requireRoleRun(); }
            @Override public Duration wallClockCap() { return budget.wallClockCap(); }
            @Override public void requireRetryWait(long pauseMillis) { budget.requireRetryWait(pauseMillis); }
            @Override public boolean hasRoom() { return budget.hasRoom(); }
            @Override public void reserve(Double declaredBound) { budget.reserveSelected(declaredBound); }
            @Override public void settleAttempt(Object costUsd, Double declaredBound) {
                budget.settleAttempt(costUsd, declaredBound);
            }
            @Override public void settleAttempt(Object costUsd, Double declaredBound, Long tokens) {
                budget.settleAttempt(costUsd, declaredBound, tokens);
            }
            @Override public void release() { budget.releaseRoleRun(); }
        };
        RoleRunner roles = new RoleRunner(config.processes(), dispatchGate, diffBaseCommit, runId,
                authorizedFailover, config.progress()).observing(config.workspace()::activity);
        if (config.sleeper() != null) roles.withSleeper(config.sleeper());
        if (config.executors() != null) roles.withExecutors(config.executors());
        if (config.availability() != null) roles.availability(config.availability());
        return roles;
    }

    private static void applyConfirmedFailover(Path root, Continuation carried,
                                               Map<String, String> authorizedFailover,
                                               RoleRunner roles) throws IOException {
        if (!carried.continuesRun() || authorizedFailover.isEmpty()) return;
        if (!"switch".equals(new ApprovalStore(root).read(carried.fromRunId()).decision())) return;
        Map<String, Object> previous = Json.parseObject(Files.readString(root.resolve(".oseer/runs")
                .resolve(carried.fromRunId()).resolve("task-run.json")));
        Map<String, Object> pending = Maps.copyMapOrNull(previous.get("failover_pending"));
        if (pending == null) return;
        if (StepQueries.vendorFailureSwitch(pending)) {
            roles.honourConfirmedVendorFailure(pending);
            Set<String> excluded = new LinkedHashSet<>(Maps.stringListOf(pending.get("quota_exhausted_profiles")));
            if (!excluded.isEmpty()) roles.excluding(excluded);
        } else {
            List<String> exhausted = Maps.stringListOf(pending.get("exhausted_profiles"));
            if (!exhausted.isEmpty()) roles.excluding(new LinkedHashSet<>(exhausted));
            List<String> failed = Maps.stringListOf(pending.get("vendor_failed_profiles"));
            if (!failed.isEmpty()) {
                Map<String, Object> copy = new LinkedHashMap<>(pending);
                copy.put("exhausted_profiles", new ArrayList<Object>(failed));
                roles.honourConfirmedVendorFailure(copy);
            }
        }
    }

    private static Map<String, Object> initializeSummary(
            Path root, ConfigLoader.Loaded loaded, UserConfig user, TaskSpec.ResolvedTask task,
            Workflow workflow, String runId, boolean dryRun, Preparation prior, Continuation carried,
            String diffBaseCommit, Map<String, String> configSnapshot, String contractHash,
            RunOverride overlay, Map<String, String> authorizedFailover, boolean reviewByRisk,
            CallPlan callPlan, RunBudget budget, List<Map<String, Object>> steps) {
        boolean reviewRequired = task.reviewOnly() || task.auditFirst() || (reviewByRisk
                && user.policy().roles().containsKey("reviewer"));
        boolean visualRoleConfigured = user.policy() != null
                && user.policy().roles().containsKey("visual_qa");

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("run_id", runId);
        summary.put("task_id", task.id());
        dev.oseer.config.ContractRef.record(summary, root, loaded.taskFile());
        if (!overlay.isEmpty()) summary.put("run_override", overlay.toMap());
        summary.put("diff_base_commit", diffBaseCommit);
        summary.put("contract_sha256", contractHash);
        summary.put("acceptance_sha256", OverseerTree.acceptanceDigest(configSnapshot,
                Platform.relativePortablePath(root, loaded.taskFile()),
                task.acceptanceFingerprint()));
        summary.put("risk", task.risk());
        if (loaded.task().mode() != null) summary.put("mode", loaded.task().mode());
        summary.put("dry_run", dryRun);
        summary.put("prepare", prior.mode());
        summary.put("max_fix_attempts", task.maxFixAttempts());
        summary.put("budget_max_role_runs", task.budget().maxRoleRuns());
        summary.put("budget_max_cost_usd", task.budget().maxCostUsd());
        if (task.budget().maxElapsedMinutes() != null) {
            summary.put("budget_max_elapsed_minutes", task.budget().maxElapsedMinutes());
        }
        if (task.budget().maxTokens() != null) {
            summary.put("budget_max_tokens", task.budget().maxTokens());
        }
        RunChain.describe(summary, budget, runId, task);
        if (carried.continuesRun() && carried.reuseJudgements()) {
            String offered = amendmentOffered(root, carried.fromRunId());
            if (offered != null) summary.put("contract_amended_from", offered);
        }
        summary.put("review_required", reviewRequired);
        summary.put("visual_qa_required", task.visualQa().required());
        summary.put("visual_qa_role", visualRoleConfigured);
        summary.put("baseline_required", !task.baselineCommands().isEmpty());
        summary.put("baseline_commands", task.baselineCommands());
        summary.put("acceptance_commands", task.acceptanceCommands());
        if (task.acceptanceEvidence().present()) {
            summary.put("acceptance_evidence", task.acceptanceEvidence().toMap());
        }
        summary.put("workflow_declared", user.policy() != null && user.policy().workflowDeclared());
        summary.put("failover_mode", user.policy() == null ? "confirm" : user.policy().failoverMode());
        summary.put("failover_on_vendor_failure",
                user.policy() == null ? "stop" : user.policy().vendorFailureMode());
        summary.put("vendor_failure_max_per_stage",
                user.policy() == null ? 1L : (long) user.policy().maxVendorFailovers());
        if (!authorizedFailover.isEmpty()) summary.put("authorized_failover", authorizedFailover);
        summary.put("workflow", workflow.toList());
        summary.put("comparison_conditions", ComparisonConditions.snapshot(
                workflow, user, task, overlay,
                stage -> selectableProfiles(stage, user, overlay, authorizedFailover),
                stage -> skipReason(stage, user, task, reviewByRisk)));
        Map<String, Object> plan = budgetPreview(callPlan, user, task);
        if (!budget.inherited().runs().isEmpty()) {
            plan.put("already_spent_by_chain", Map.of(
                    "runs", budget.inherited().runs(),
                    "role_runs", budget.inherited().roleRuns(),
                    "fix_attempts", budget.inherited().fixAttempts(),
                    "calls_remaining_under_cap", (long) budget.remaining()));
        }
        summary.put("budget_plan", plan);
        if (prior.estimateAtReservation() != null) {
            summary.put("budget_plan_at_reservation", prior.estimateAtReservation());
            summary.put("reservation_matched_contract", prior.reservationMatchedContract());
        }
        List<Map<String, Object>> inapplicable = new ArrayList<>();
        for (Workflow.Stage stage : workflow.stages()) {
            String why = skipReason(stage, user, task, reviewByRisk);
            if (why != null) inapplicable.add(Map.of("stage", stage.name(), "reason", why));
        }
        summary.put("inapplicable_stages", inapplicable);
        summary.put("steps", steps);
        if (carried.continuesRun()) summary.put("continued_from", carried.fromRunId());
        if (carried.carriesRejection()) summary.put("carries_human_rejection", true);
        return summary;
    }

    private static void narrateContinuationNote(Continuation carried, Progress progress) {
        if (carried.carriesRejection()) {
            progress.line("note  starting from the rejection recorded on " + carried.fromRunId()
                    + "; the implementer is given its reason verbatim");
            progress.blank();
        } else if (carried.carriesNote()) {
            progress.line("note  starting from the advance recorded on " + carried.fromRunId()
                    + "; the implementer is given that note verbatim");
            progress.blank();
        }
    }

    private static Outcome runWorkflowGuarded(
            ConfigLoader.Loaded loaded, Map<String, String> configSnapshot,
            EvidenceLedger ledger, Map<String, Object> summary, List<Map<String, Object>> steps,
            RunBudget budget, WorkflowEngine engine, LoopSettlement settlement, boolean dryRun)
            throws Exception {
        try (InterruptionGuard guard = new InterruptionGuard(
                () -> settlement.recordInterruption(ledger, summary, steps, engine.attempt(), budget),
                !dryRun)) {
            try {
                try {
                    engine.run();
                    return null;
                } finally {
                    if (!guard.conclude()) InterruptionGuard.yieldToShutdown();
                }
            } catch (StopException stopped) {
                if ("contract_mutated".equals(stopped.reason())) {
                    ContractWatch.recordContractChanges(loaded, configSnapshot, summary);
                }
                return settlement.stop(ledger, summary, stopped.reason(), steps, engine.attempt(), budget);
            } catch (RunBudget.ExceededException exceeded) {
                summary.put("budget_stop", exceeded.getMessage());
                summary.put("budget_limit_hit", exceeded.limit());
                return settlement.stop(ledger, summary, "budget_exhausted", steps, engine.attempt(), budget);
            } catch (WorktreeLease.Refused refused) {
                summary.put("resolution", refused.getMessage());
                summary.put("execution_state", refused.report().get("execution_state"));
                return settlement.stop(ledger, summary, refused.code(), steps, engine.attempt(), budget);
            } catch (HomeCorpus.UnavailableException unavailable) {
                summary.put("corpus_status", "error");
                summary.put("corpus_error", unavailable.getMessage());
                return settlement.stop(ledger, summary, "ledger_unavailable", steps, engine.attempt(), budget);
            } catch (Exception unexpected) {
                LOG.warn("Unexpected error during workflow execution", unexpected);
                summary.put("unexpected_error", Map.of(
                        "type", unexpected.getClass().getName(),
                        "message", String.valueOf(unexpected.getMessage())));
                return settlement.stop(ledger, summary, "unexpected_error", steps, engine.attempt(), budget);
            }
        }
    }

    private static List<String> finalizeAccounting(
            Map<String, Object> summary, List<Map<String, Object>> steps, RunBudget budget,
            String runId, TaskSpec.ResolvedTask task, int attempt, boolean dryRun) {
        summary.put("attempts_used", (long) attempt);
        summary.put("total_cost_usd", budget.spent());
        summary.put("cost_status", budget.unpriced() > 0
                ? (budget.spent() > 0 ? "partial" : "unknown") : "reported");
        summary.put("role_runs", (long) budget.runs());
        summary.put("unpriced_calls", (long) budget.unpriced());
        if (budget.unpricedCharge() > 0) {
            summary.put("cost_cap_unpriced_charge_usd", budget.unpricedCharge());
        }
        summary.put("cost_ceiling_binding", budget.chainUnpriced() == 0);
        RunBudgetSummary.tokens(summary, budget);
        RunChain.describe(summary, budget, runId, task, attempt);
        List<String> stale = StepQueries.staleJudgements(steps);
        if (!stale.isEmpty()) summary.put("stale_judgements", stale);
        if (!dryRun) RunCompletion.describeCompletion(summary);
        summary.put("ok", true);
        return stale;
    }

    /** Plans the same set of stages for preparation reservations and execution. */
    static CallPlan planFor(Workflow workflow, UserConfig user, TaskSpec.ResolvedTask task,
                            List<String> preparationStages) {
        return WorkflowAdmission.planFor(workflow, user, task, preparationStages);
    }

    /** Lists the roles the saved task settings would dispatch. */
    public static List<Map<String, Object>> dispatchPreview(Path root, ConfigLoader.Loaded loaded,
                                                            UserConfig user,
                                                            RoleResolver.Availability availability) {
        return WorkflowPreview.dispatchPreview(root, loaded, user, availability);
    }

    /** Lists the roles after applying this invocation's settings. */
    public static List<Map<String, Object>> dispatchPreview(Path root, ConfigLoader.Loaded loaded,
                                                            UserConfig user,
                                                            RoleResolver.Availability availability,
                                                            RunOverride invocation) {
        return WorkflowPreview.dispatchPreview(root, loaded, user, availability, invocation);
    }

    /** Returns the roster, estimated call count, and settings problems for a fresh run. */
    public static Map<String, Object> settingsPreview(Path root, ConfigLoader.Loaded loaded,
                                                      UserConfig user, RunOverride invocation,
                                                      RoleResolver.Availability availability) {
        return WorkflowPreview.settingsPreview(root, loaded, user, invocation, availability);
    }

    /** Returns the admitted roster for manual classification. */
    public static List<TaskRouting.Target> classificationTargets(Path root, ConfigLoader.Loaded loaded,
                                                                 UserConfig user,
                                                                 RoleResolver.Availability availability)
            throws Exception {
        return WorkflowPreview.classificationTargets(root, loaded, user, availability);
    }

    static RunOverride handedOver(Path root, String runId) {
        Path file = root.resolve(".oseer/runs").resolve(runId).resolve(EvidenceLedger.RUN_OVERRIDE);
        if (!Files.isRegularFile(file)) return RunOverride.NONE;
        try {
            return RunOverride.fromMap(Json.parseObject(Files.readString(file)));
        } catch (Exception unreadable) {
            throw new IllegalArgumentException("cannot read run override " + file, unreadable);
        }
    }

    public static RunOverride priorOverride(Path root, String runId) throws IOException {
        Map<String, Object> summary = Json.parseObject(Files.readString(root.resolve(".oseer/runs")
                .resolve(runId).resolve("task-run.json")));
        Object raw = summary.get("run_override");
        if (raw == null) return RunOverride.NONE;
        Map<String, Object> value = Maps.copyMapOrNull(raw);
        if (value == null) throw new IllegalArgumentException("invalid prior run override");
        return RunOverride.fromMap(value);
    }

    /** Leave an overlay for the run {@code runId} will be, before its process exists. */
    public static void handOver(Path root, String runId, RunOverride overlay) throws IOException {
        if (overlay == null || overlay.isEmpty()) return;
        Path directory = root.resolve(".oseer/runs").resolve(runId);
        Files.createDirectories(directory);
        Files.writeString(directory.resolve(EvidenceLedger.RUN_OVERRIDE),
                Json.writePretty(overlay.toMap()) + System.lineSeparator(),
                StandardCharsets.UTF_8);
    }

    public static RoleRunner.DispatchGate amendmentGate(Path root, String runId, TaskSpec.Budget ceilings,
                                                        LongSupplier nanos) {
        return RunBudget.amendmentGate(root, runId, ceilings, nanos);
    }

    static RoleRunner.DispatchGate preparationGate(TaskSpec.Budget ceilings) {
        return RunBudget.preparationGate(ceilings);
    }

    public static String unprovenReason(Map<String, Object> summary) {
        String provenance = String.valueOf(summary.get("writer_provenance"));
        List<String> vendors = Maps.stringListOf(summary.get("writer_vendors"));
        String these = !vendors.isEmpty()
                ? "; this run's writers were " + String.join(", ", vendors)
                : "";
        if ("unknown_preexisting_candidate".equals(provenance)) {
            return " (the tree already differed from the diff base when the run started, and nobody "
                    + "recorded who wrote that part" + these + ". If you know its authors, name their "
                    + "vendors in the task's prior_writers and start a new run)";
        }
        if ("unknown_tree_moved".equals(provenance)) {
            return " (the tree changed outside Overseer since the run this one continues" + these + ")";
        }
        return " (who wrote the candidate is not recorded, so no reading can be called independent)";
    }
}
