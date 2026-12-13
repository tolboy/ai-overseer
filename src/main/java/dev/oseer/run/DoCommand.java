package dev.oseer.run;

import dev.oseer.approval.ApprovalStore;
import dev.oseer.approval.HumanDecision;
import dev.oseer.config.ConfigLoader;
import dev.oseer.config.PlannerDraft;
import dev.oseer.config.Profile;
import dev.oseer.config.ProjectConfig;
import dev.oseer.config.ProjectInitializer;
import dev.oseer.config.RunOverride;
import dev.oseer.config.TaskDraft;
import dev.oseer.config.TaskSpec;
import dev.oseer.config.UserConfig;
import dev.oseer.config.Workflow;
import dev.oseer.core.OseerLog;
import dev.oseer.execution.Isolation;
import dev.oseer.execution.ModelCheck;
import dev.oseer.execution.WorktreeLease;
import dev.oseer.git.GitWorktreeIsolation;
import dev.oseer.json.Json;
import dev.oseer.ledger.EvidenceLedger;
import dev.oseer.process.ProcessRunner;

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
import java.util.TreeSet;

/**
 * The one command an operator should have to run:
 *
 *   oseer do "what you want" --project C:/path/to/repo
 *
 * <p>Delegates flag parsing to {@link DoArguments}, git/Orca isolation and setup to
 * {@link DoIsolation}, and preparation stop recording/measurement to
 * {@link PreparationStopRecorder}.
 */
public final class DoCommand {

    private static final OseerLog LOG = OseerLog.of(DoCommand.class);

    static final Set<String> VALUE_FLAGS = DoArguments.VALUE_FLAGS;
    static final Set<String> SWITCH_FLAGS = DoArguments.SWITCH_FLAGS;

    public record Options(Path project, String goal, String scope, String risk, String taskId,
                          String runId, String baseRef, boolean inPlace, boolean dryRun,
                          boolean conductor, boolean autoRejectGates, boolean initRepo,
                          boolean draftOnly, String isolation, String prepare, String mode,
                          Long maxRoleRuns, Double maxCostUsd) {
        public Options {
            prepare = Preparation.parseMode(prepare);
            if (mode != null && !TaskSpec.DRAFT_MODES.contains(mode)) {
                throw new IllegalArgumentException("--mode must be one of " + new TreeSet<>(TaskSpec.DRAFT_MODES));
            }
            if (maxRoleRuns != null && (maxRoleRuns < 1 || maxRoleRuns > 50)) {
                throw new IllegalArgumentException("--max-role-runs must be 1..50");
            }
            if (maxCostUsd != null && (!Double.isFinite(maxCostUsd) || maxCostUsd < 0 || maxCostUsd > 10000)) {
                throw new IllegalArgumentException("--max-cost-usd must be 0..10000");
            }
        }

        public Options(Path project, String goal, String scope, String risk, String taskId,
                       String runId, String baseRef, boolean inPlace, boolean dryRun,
                       boolean conductor, boolean autoRejectGates, boolean initRepo,
                       boolean draftOnly, String isolation, String prepare, String mode) {
            this(project, goal, scope, risk, taskId, runId, baseRef, inPlace, dryRun, conductor,
                    autoRejectGates, initRepo, draftOnly, isolation, prepare, mode, null, null);
        }

        public Options(Path project, String goal, String scope, String risk, String taskId,
                       String runId, String baseRef, boolean inPlace, boolean dryRun,
                       boolean conductor, boolean autoRejectGates, boolean initRepo,
                       boolean draftOnly, String isolation, String prepare) {
            this(project, goal, scope, risk, taskId, runId, baseRef, inPlace, dryRun,
                    conductor, autoRejectGates, initRepo, draftOnly, isolation, prepare, null);
        }

        public Options(Path project, String goal, String scope, String risk, String taskId,
                       String runId, String baseRef, boolean inPlace, boolean dryRun,
                       boolean conductor, boolean autoRejectGates, boolean initRepo,
                       boolean draftOnly, String isolation) {
            this(project, goal, scope, risk, taskId, runId, baseRef, inPlace, dryRun,
                    conductor, autoRejectGates, initRepo, draftOnly, isolation, "off");
        }

        public Options(Path project, String goal, String scope, String risk, String taskId,
                       String runId, String baseRef, boolean inPlace, boolean dryRun,
                       boolean conductor, boolean autoRejectGates, boolean initRepo) {
            this(project, goal, scope, risk, taskId, runId, baseRef, inPlace, dryRun,
                    conductor, autoRejectGates, initRepo, false, null);
        }

        public Options(Path project, String goal, String scope, String risk, String taskId,
                       String runId, String baseRef, boolean inPlace, boolean dryRun) {
            this(project, goal, scope, risk, taskId, runId, baseRef, inPlace, dryRun,
                    false, false, false);
        }

        public Options(Path project, String goal, String scope, String risk, String taskId,
                       String runId, String baseRef, boolean inPlace, boolean dryRun,
                       boolean conductor, boolean autoRejectGates) {
            this(project, goal, scope, risk, taskId, runId, baseRef, inPlace, dryRun,
                    conductor, autoRejectGates, false);
        }
    }

    public record Outcome(boolean ok, String code, Path project, Path worktree, String taskId,
                          Map<String, Object> report) {}

    private final ProcessRunner processes;
    private final Progress progress;
    private final Workspace.Source board;
    private final boolean watch;
    private final boolean orcaGate;
    private final RunOverride override;
    private RunReadiness readiness;
    private TaskRouting taskRouting;
    /** Prepare and plan-review rows from a dry run that already resolved them. */
    private List<Map<String, Object>> pendingPreparationCast = List.of();

    public DoCommand(ProcessRunner processes) { this(processes, Progress.SILENT); }

    public DoCommand(ProcessRunner processes, Progress progress) {
        this(processes, progress, Workspace.Source.NONE, false);
    }

    public DoCommand(ProcessRunner processes, Progress progress, Workspace.Source board, boolean watch) {
        this(processes, progress, board, watch, false);
    }

    public DoCommand(ProcessRunner processes, Progress progress, Workspace.Source board,
                     boolean watch, boolean orcaGate) {
        this(processes, progress, board, watch, orcaGate, RunOverride.NONE);
    }

    public DoCommand(ProcessRunner processes, Progress progress, Workspace.Source board,
                     boolean watch, boolean orcaGate, RunOverride override) {
        this.processes = processes;
        this.progress = progress == null ? Progress.SILENT : progress;
        this.board = board == null ? Workspace.Source.NONE : board;
        this.watch = watch;
        this.orcaGate = orcaGate;
        this.override = override == null ? RunOverride.NONE : override;
    }

    public DoCommand withTaskRouting(TaskRouting next) {
        taskRouting = next;
        return this;
    }

    public DoCommand withReadiness(RunReadiness next) {
        readiness = next;
        return this;
    }

    private DoCommand keepReadiness(DoCommand copy) {
        copy.readiness = readiness;
        copy.taskRouting = taskRouting;
        return copy;
    }

    public DoCommand withOrcaGate(boolean publish) {
        return keepReadiness(new DoCommand(processes, progress, board, watch, publish, override));
    }

    public DoCommand withOverride(RunOverride next) {
        return keepReadiness(new DoCommand(processes, progress, board, watch, orcaGate, next));
    }

    public DoCommand withWorkspace(Workspace.Source source, boolean watch) {
        return keepReadiness(new DoCommand(processes, progress, source, watch, orcaGate, override));
    }

    public static boolean argumentsCanCarryNonAscii() {
        return DoArguments.argumentsCanCarryNonAscii();
    }

    static boolean looksMangled(String goal) {
        return DoArguments.looksMangled(goal);
    }

    public static Options parse(String[] args) {
        return DoArguments.parse(args);
    }

    public Outcome run(Options options, UserConfig user) throws Exception {
        pendingPreparationCast = List.of();
        Path requested = options.project();
        if (looksMangled(options.goal())) {
            return fail("goal_mangled_by_console_encoding", requested, requested, null,
                    "the goal arrived as \"" + options.goal() + "\". This JVM decodes command-line "
                            + "arguments with sun.jnu.encoding=" + System.getProperty("sun.jnu.encoding")
                            + ", which cannot represent the characters you typed, and no JVM flag "
                            + "changes that. Write the goal to a UTF-8 file and pass "
                            + "--goal-file <path>, or enable the Windows setting \"Use Unicode UTF-8 "
                            + "for worldwide language support\". Refusing rather than writing a "
                            + "contract full of question marks.");
        }
        if (!Files.isDirectory(requested)) {
            return fail("project_not_found", requested, requested, null, "not a directory: " + requested);
        }
        if (!Files.exists(requested.resolve(".git"))) {
            if (!options.initRepo()) {
                return fail("not_a_git_repository", requested, requested, null,
                        "oseer do requires a Git repository so isolation and blast-radius have a "
                                + "merge-base. For a new project, pass --init-repo: oseer will run "
                                + "git init and commit whatever is already here as the baseline");
            }
            try {
                DoIsolation.initializeRepository(processes, requested);
            } catch (Exception cannotInitialize) {
                return fail("git_init_failed", requested, requested, null,
                        "could not create a repository in " + requested + ": "
                                + cannotInitialize.getMessage());
            }
        }

        String taskId = options.taskId() != null ? options.taskId() : TaskDraft.slug(options.goal());
        String runId = options.runId() != null ? options.runId()
                : "do-" + taskId + "-" + Long.toUnsignedString(System.currentTimeMillis(), 36);

        Isolation.Placement placement;
        String isolateFrom = options.baseRef();
        String backend = options.inPlace() ? "none" : "unknown";
        if (options.inPlace()) {
            placement = Isolation.Placement.inPlace(requested);
        } else {
            try {
                isolateFrom = DoIsolation.branchToIsolateFrom(processes, requested, options.baseRef());
                Isolation isolation = DoIsolation.isolationFor(processes, options, requested);
                backend = isolation instanceof GitWorktreeIsolation ? "git" : "orca";
                placement = isolation.isolate(requested, "w-" + taskId, isolateFrom);
            } catch (Isolation.IsolationException isolation) {
                return fail(isolation.code(), requested, requested, taskId, isolation.getMessage());
            }
        }

        Path root = placement.path();
        String expectedWorktree = System.getenv("OSEER_UI_EXPECTED_WORKTREE");
        if (!options.dryRun() && expectedWorktree != null && !Path.of(expectedWorktree).equals(root.toRealPath())) {
            return fail("preview_stale", requested, root, taskId,
                    "the checkout has changed since the preview; preview the run again");
        }
        String worktreeFile = System.getenv("OSEER_UI_WORKTREE_FILE");
        if (worktreeFile != null && !worktreeFile.isBlank()) {
            ModelCheck.atomicWrite(Path.of(worktreeFile), root.toRealPath().toString());
        }

        try (var execution = WorktreeLease.acquire(root, runId)) {
            TaskLoop.settleFinishedOrcaWorkers(root, user, processes, orcaGate);
            WorktreeLease.requireLocalDispatch(root);
            return runOwned(options, user, requested, root, placement, backend, taskId, runId,
                    isolateFrom, execution);
        } catch (WorktreeLease.Refused refused) {
            Outcome outcome = fail(refused.code(), requested, root, taskId, refused.getMessage());
            outcome.report().putAll(refused.report());
            outcome.report().put("next_step", NextStep.of(refused.code(), outcome.report(), root));
            return outcome;
        }
    }

    private Outcome runOwned(Options options, UserConfig user, Path requested, Path root,
                             Isolation.Placement placement, String backend, String taskId, String runId,
                             String isolateFrom, WorktreeLease.Scope execution) throws Exception {
        pendingPreparationCast = List.of();
        if (!Files.isRegularFile(root.resolve(".oseer/project.yaml"))) {
            try {
                new ProjectInitializer().initialize(root, options.baseRef());
            } catch (Exception cannotInfer) {
                return fail("project_not_initialized", requested, root, taskId,
                        cannotInfer.getMessage() + " — create .oseer/project.yaml with this "
                                + "project's real check commands, then run oseer do again");
            }
        }

        ConfigLoader loader = new ConfigLoader();
        Path projectFile = root.resolve(".oseer/project.yaml");
        ProjectConfig project = ProjectConfig.parse(Files.readString(projectFile), projectFile.toString());
        String scope = options.scope();
        if (scope == null) {
            if (project.scopes().size() == 1) {
                scope = project.scopes().keySet().iterator().next();
            } else {
                return fail("scope_required", requested, root, taskId,
                        "project has multiple scopes " + project.scopes().keySet()
                                + "; pass --scope <name> rather than guessing a blast radius");
            }
        }
        if (!project.scopes().containsKey(scope)) {
            return fail("scope_unknown", requested, root, taskId,
                    "scope '" + scope + "' is not defined. Available: " + project.scopes().keySet());
        }
        String risk = options.risk() != null ? options.risk() : project.defaultRisk();
        if (options.risk() == null && "quick".equals(options.mode())) risk = "low";
        if (options.risk() == null && "refactor".equals(options.mode()) && "low".equals(risk)) risk = "medium";
        if (!ProjectConfig.RISK_LEVELS.contains(risk)) {
            return fail("risk_unknown", requested, root, taskId, "risk must be one of " + ProjectConfig.RISK_LEVELS);
        }

        List<String> defaultCommands = project.defaultChecks() == null ? List.of()
                : project.checks().getOrDefault(project.defaultChecks(), List.of());
        Path taskFile = root.resolve(".oseer/tasks").resolve(taskId + ".yaml");
        boolean contractExists = Files.isRegularFile(taskFile);
        if ("bug".equals(options.mode()) && !contractExists) {
            return fail("task_mode_conflict", requested, root, taskId,
                    "mode: bug needs an existing task contract with a reproduce command in its acceptance checks");
        }
        if ("refactor".equals(options.mode()) && ("low".equals(risk) || project.defaultBaselineChecks() == null
                || project.checks().getOrDefault(project.defaultBaselineChecks(), List.of()).isEmpty())) {
            return fail("task_mode_conflict", requested, root, taskId,
                    "mode: refactor needs medium or high risk and defaults.baseline_checks in project.yaml");
        }

        boolean plannerConfigured = user != null && user.policy() != null
                && user.policy().roles().containsKey("planner");
        boolean dispatchPlanner = Preparation.shouldDispatch(options.prepare(), contractExists)
                && ("always".equals(options.prepare()) || plannerConfigured);
        // A contract a stopped plan left behind with browser scenarios the harness cannot run is
        // not a plan to reuse: auto reused it and the preflight refused every new start of the
        // same goal (live 2026-12-12). Plan it again instead.
        boolean contractReplaced = false;
        if (!dispatchPlanner && plannerConfigured && contractExists && "auto".equals(options.prepare())) {
            String unrunnable = null;
            try {
                unrunnable = new dev.oseer.gate.VisualQaRunner(processes).contractProblem(loader.load(root, taskId));
            } catch (Exception unreadable) {
                // The preflight reports an unreadable contract under its own name.
            }
            // A contract a person wrote or edited is not replaced: the preflight names the step
            // that cannot run, and the person corrects it.
            if (unrunnable != null && PlannerDrafts.unedited(root, taskId)) {
                progress.line("prep  the existing contract's browser scenarios cannot run; planning again");
                dispatchPlanner = true;
                contractReplaced = true;
            }
        }

        if (dispatchPlanner && contractExists) {
            Outcome conflict = validateExistingContractBeforePlan(requested, root, taskFile, taskId, options, scope, risk);
            if (conflict != null) return conflict;
        }

        TaskDraft.Written drafted;
        Map<String, Object> planReview = null;
        TaskLoop.Preparation preparation = new TaskLoop.Preparation(options.prepare(), false, 0, 0, 0, false);
        CallPlan preparationPlan = null;
        Workspace card = null;
        long preparationCap = 1;

        if (dispatchPlanner) {
            PreparedPlan result = runPlannerPreparation(options, user, project, loader, requested, root,
                    placement, backend, taskId, runId, scope, risk, taskFile, contractExists, contractReplaced);
            if (result.earlyExit() != null) return result.earlyExit();
            drafted = result.drafted();
            planReview = result.planReview();
            preparation = result.preparation();
            preparationPlan = result.preparationPlan();
            card = result.card();
            preparationCap = result.preparationCap();
        } else if ("auto".equals(options.prepare()) && contractExists) {
            try {
                drafted = TaskDraft.requireSameIntent(taskFile, taskId, options.goal(), scope, risk);
            } catch (TaskDraft.TaskConflict conflict) {
                return fail("task_conflict", requested, root, taskId, conflict.getMessage());
            }
        } else {
            try {
                drafted = new TaskDraft().write(root, taskId, options.goal(), scope, risk, defaultCommands.isEmpty());
            } catch (TaskDraft.TaskConflict conflict) {
                return fail("task_conflict", requested, root, taskId, conflict.getMessage());
            }
        }

        if (!dispatchPlanner) {
            String modeProblem = TaskDraft.applyMode(drafted, options.mode());
            if (modeProblem != null) return fail("task_mode_conflict", requested, root, taskId, modeProblem);
            String budgetProblem = TaskDraft.applyBudgets(drafted, options.maxRoleRuns(), options.maxCostUsd());
            if (budgetProblem != null) return fail("task_budget_conflict", requested, root, taskId, budgetProblem);
            if (!contractExists && options.maxRoleRuns() == null && !"quick".equals(options.mode())
                    && user != null && user.policy() != null) {
                maybeRaiseDefaultCallCap(drafted.file(), loader, root, taskId, user, 0, options.draftOnly());
            }
        }

        ConfigLoader.Loaded loaded = loader.load(root, taskId);
        if (card != null) {
            card.note("planner compiled " + taskId + " to .oseer/tasks/" + taskId
                    + ".yaml; no writer has been dispatched");
            card.show(drafted.file(), runId, "oseer " + runId + " contract");
        }
        if (!dispatchPlanner && "git".equals(backend) && "created".equals(placement.reason())) {
            String failedSetup = DoIsolation.runSetup(processes, progress, loaded.project().setup(), root);
            if (failedSetup != null) return fail("setup_failed", requested, root, taskId, failedSetup);
        }
        if (options.draftOnly()) {
            return finishDraftOnly(options, user, requested, root, placement, drafted, taskId, runId,
                    scope, risk, dispatchPlanner, preparationPlan, preparationCap, planReview, card);
        }
        if (!dispatchPlanner && "auto".equals(options.prepare())) {
            try {
                preparation = Preparation.recordSkipped(root, runId, taskId, options.prepare(), user.home());
            } catch (EvidenceLedger.RunExistsException duplicate) {
                return fail("run_id_exists", requested, root, taskId, duplicate.getMessage());
            }
        }
        if (options.conductor()) {
            execution.close();
            return runWithConductor(options, requested, root, placement, backend, drafted, loaded, taskId,
                    runId, scope, risk, isolateFrom);
        }
        return runDirectLoop(options, user, requested, root, placement, backend, drafted, loaded, taskId,
                runId, scope, risk, isolateFrom, preparation, planReview, card);
    }

    private record PreparedPlan(TaskDraft.Written drafted, Map<String, Object> planReview,
                                TaskLoop.Preparation preparation, CallPlan preparationPlan,
                                Workspace card, long preparationCap, Outcome earlyExit) {}

    private Outcome validateExistingContractBeforePlan(Path requested, Path root, Path taskFile, String taskId,
                                                       Options options, String scope, String risk) {
        try {
            TaskSpec existing = TaskSpec.parse(Files.readString(taskFile, StandardCharsets.UTF_8), taskFile.toString());
            String conflict = PlannerDraft.intentConflict(taskId, options.goal(), scope, risk, existing, taskFile);
            if (conflict != null) return fail("task_conflict", requested, root, taskId, conflict);
            TaskDraft.Written onDisk = new TaskDraft.Written(taskFile, taskId, true);
            String modeProblem = TaskDraft.applyMode(onDisk, options.mode());
            if (modeProblem != null) return fail("task_mode_conflict", requested, root, taskId, modeProblem);
            String budgetProblem = TaskDraft.applyBudgets(onDisk, options.maxRoleRuns(), options.maxCostUsd());
            if (budgetProblem != null) return fail("task_budget_conflict", requested, root, taskId, budgetProblem);
            return null;
        } catch (RuntimeException unreadable) {
            return fail("task_conflict", requested, root, taskId, "task '" + taskId
                    + "' already exists but cannot be validated: " + unreadable.getMessage());
        } catch (Exception io) {
            return fail("task_conflict", requested, root, taskId, "task '" + taskId
                    + "' already exists but cannot be validated: " + io.getMessage());
        }
    }

    private PreparedPlan runPlannerPreparation(
            Options options, UserConfig user, ProjectConfig project, ConfigLoader loader,
            Path requested, Path root, Isolation.Placement placement, String backend,
            String taskId, String runId, String scope, String risk, Path taskFile,
            boolean contractExists, boolean contractReplaced) throws Exception {
        TaskSpec.ResolvedTask measured = PreparationStopRecorder.measureForReservation(
                root, project, taskId, options, scope, risk, contractExists);
        TaskSpec.Budget ceilings = measured.budget();
        boolean explicitBudget = options.maxRoleRuns() != null || options.maxCostUsd() != null
                || "quick".equals(options.mode());
        boolean explicitCallCap = options.maxRoleRuns() != null || "quick".equals(options.mode())
                || (contractExists && Files.isRegularFile(taskFile)
                && TaskSpec.hasExplicitMaxRoleRuns(Files.readString(taskFile, StandardCharsets.UTF_8)));
        if (explicitBudget && ceilings.maxRoleRuns() < Preparation.payingStages(user).size()) {
            return new PreparedPlan(null, null, null, null, null, 0,
                    fail("budget_insufficient_to_finish", requested, root, taskId,
                            "max_role_runs cannot fit the planner and plan review"));
        }

        if (!override.isEmpty()) {
            dev.oseer.role.RoleRunner precheckRoles = new dev.oseer.role.RoleRunner(processes);
            override.pin(precheckRoles);
            precheckRoles.overlay(override);
            String overlayProblem = Preparation.overlayProblem(root, user, precheckRoles, override);
            if (overlayProblem != null) {
                return new PreparedPlan(null, null, null, null, null, 0,
                        fail("run_override_invalid", requested, root, taskId, overlayProblem));
            }
        }

        if (!options.dryRun() && readiness != null) {
            Outcome checkFailed = checkPreparationReadiness(options, user, root, requested, taskId, runId, measured);
            if (checkFailed != null) return new PreparedPlan(null, null, null, null, null, 0, checkFailed);
        }

        if ("git".equals(backend) && "created".equals(placement.reason())) {
            String failedSetup = DoIsolation.runSetup(processes, progress, project.setup(), root);
            if (failedSetup != null) {
                return new PreparedPlan(null, null, null, null, null, 0,
                        fail("setup_failed", requested, root, taskId, failedSetup));
            }
        }

        CallPlan preparationPlan = null;
        long preparationCap = 1;
        if (user.policy() != null) {
            if (options.draftOnly()) {
                preparationPlan = new CallPlan(user.policy().workflow(), stage -> true, Preparation.payingStages(user));
                preparationCap = explicitBudget ? ceilings.maxRoleRuns() : Preparation.payingStages(user).size();
            } else {
                preparationPlan = TaskLoop.planFor(user.policy().workflow(), user, measured,
                        Preparation.payingStages(user));
                preparationCap = measured.budget().maxRoleRuns();
                if (!explicitCallCap && (!contractExists || contractReplaced)
                        && preparationPlan.minimumToFinish() > preparationCap) {
                    preparationCap = Math.min(50L, preparationPlan.minimumToFinish());
                }
            }
        }
        try {
            Map<String, Object> reservation = new LinkedHashMap<>();
            reservation.put("prepare", options.prepare());
            if (preparationPlan != null) {
                reservation.put("budget_plan", preparationPlan.toMap(preparationCap, user.policy().repairReserve()));
            }
            new EvidenceLedger(root, runId, user.home()).reserveWorkflowRun(taskId, reservation);
        } catch (EvidenceLedger.RunExistsException duplicate) {
            return new PreparedPlan(null, null, null, null, null, 0,
                    fail("run_id_exists", requested, root, taskId, duplicate.getMessage()));
        }

        Workspace card = null;
        if (!options.dryRun()) {
            card = Workspace.guarded(this.board.at(root));
            if (watch) card.watch(root.resolve(".oseer/runs").resolve(runId).resolve("narration.log"), runId);
        }
        Preparation runner = new Preparation(processes, progress).withWorkspace(card)
                .withOverride(override)
                .withDraftOptions(options.mode(), options.maxRoleRuns(), options.maxCostUsd());
        if (explicitBudget && !options.dryRun()) runner.within(TaskLoop.preparationGate(ceilings));
        Preparation.Outcome prepared = runner.run(root, project, user, taskId, runId,
                options.goal(), scope, risk, PlannerDraft.Access.DO_DEFAULT, options.dryRun());
        // A contract the planner replaces because its scenarios cannot run is previewed as a
        // new one: the loop's preflight would otherwise judge the file about to be replaced.
        boolean keptContract = contractExists && !contractReplaced;
        if (options.dryRun() && keptContract) {
            // The new-contract dry run returns before the loop. An existing contract
            // continues into the loop, which has no prepare stage of its own.
            pendingPreparationCast = preparationCast(prepared);
        }
        if (!prepared.ok()) {
            Map<String, Object> report = fail(prepared.code(), requested, root, taskId,
                    prepared.message() == null ? prepared.code() : prepared.message()).report();
            report.put("prepare", options.prepare());
            report.put("run_id", runId);
            report.put("preparation_role_runs", (long) prepared.roleRuns());
            report.put("preparation_cost_usd", prepared.costUsd());
            report.put("preparation_unpriced", (long) prepared.unpriced());
            if (prepared.planReview() != null) report.put("plan_review", prepared.planReview());
            if (prepared.written() != null) report.put("task_file", prepared.written().file().toString());
            report.put("goal", options.goal());
            // What a `replan` needs to plan again when the planner stopped before any contract.
            report.put("scope", scope);
            report.put("risk", risk);
            // What a `replan` must keep: plan only, the limits, the reviewers and the models chosen.
            report.put(PlanIntent.KEY, PlanIntent.of(options, user, override).toMap());
            if (!options.dryRun()) recordPreparationStop(root, user, taskId, runId, prepared, report);
            PreparationStopRecorder.attachCorpusVisibility(report, root, runId, user.home());
            return new PreparedPlan(null, null, null, null, null, 0,
                    new Outcome(false, prepared.code(), requested, root, taskId, report));
        }

        if (options.dryRun() && prepared.written() == null && !keptContract) {
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("ok", true);
            report.put("code", "dry_run");
            report.put("prepare", options.prepare());
            report.put("goal", options.goal());
            report.put("task_id", taskId);
            report.put("run_id", runId);
            report.put("project", String.valueOf(requested));
            report.put("worktree", String.valueOf(root));
            report.put("isolated", placement.isolated());
            report.put("scope", scope);
            report.put("risk", risk);
            report.put("lands", false);
            if (preparationPlan != null) {
                report.put("budget_plan", preparationPlan.toMap(preparationCap, user.policy().repairReserve()));
            }
            // No contract yet. The preparation dry run already resolved prepare and plan-review,
            // and the overlay cast is what the workflow would dispatch from the draft inputs.
            List<Map<String, Object>> cast = new ArrayList<>(preparationCast(prepared));
            RunOverride shown = override == null ? RunOverride.NONE : override;
            // An explicit draft mode is not a review. review_required can then be skipped
            // when the risk does not require it, instead of staying undecided.
            Boolean reviewOnly = options.mode() == null ? null : Boolean.FALSE;
            cast.addAll(WorkflowPreview.overlayCast(user, shown, risk, reviewOnly, null));
            report.put("cast", cast);
            if (prepared.planReview() != null) report.put("plan_review", prepared.planReview());
            PreparationStopRecorder.attachCorpusVisibility(report, root, runId, user.home());
            return new PreparedPlan(null, null, null, null, null, 0,
                    new Outcome(true, "dry_run", requested, root, taskId, report));
        }

        TaskDraft.Written drafted;
        if (prepared.written() == null && contractExists) {
            drafted = new TaskDraft.Written(taskFile, taskId, true);
        } else if (prepared.written() == null) {
            Map<String, Object> report = fail("planner_draft_invalid", requested, root, taskId,
                    "planner produced no contract").report();
            report.put("run_id", runId);
            PreparationStopRecorder.attachCorpusVisibility(report, root, runId, user.home());
            return new PreparedPlan(null, null, null, null, null, 0,
                    new Outcome(false, "planner_draft_invalid", requested, root, taskId, report));
        } else {
            drafted = prepared.written();
        }
        if (!options.dryRun() && !explicitCallCap && user.policy() != null) {
            maybeRaiseDefaultCallCap(drafted.file(), loader, root, taskId, user,
                    prepared.roleRuns(), options.draftOnly());
        }

        TaskLoop.Preparation preparation = new TaskLoop.Preparation(
                options.prepare(), true, prepared.roleRuns(), prepared.costUsd(), prepared.unpriced(), true,
                prepared.tokens(), prepared.unmetered());
        Map<String, Object> compiledPlan = null;
        if (user.policy() != null && !options.draftOnly()) {
            try {
                TaskSpec.ResolvedTask compiled = loader.load(root, taskId).resolved();
                compiledPlan = TaskLoop.planFor(user.policy().workflow(), user, compiled,
                                Preparation.payingStages(user))
                        .toMap(compiled.budget().maxRoleRuns(), user.policy().repairReserve());
            } catch (Exception unreadable) {
                LOG.debug("Ignoring unreadable compiled contract when updating preparation budget plan", unreadable);
            }
        }
        new EvidenceLedger(root, runId, user.home())
                .markPrepared(prepared.roleRuns(), prepared.costUsd(), prepared.unpriced(),
                        prepared.tokens(), prepared.unmetered(), compiledPlan);
        return new PreparedPlan(drafted, prepared.planReview(), preparation, preparationPlan,
                card, preparationCap, null);
    }

    private static List<Map<String, Object>> preparationCast(Preparation.Outcome prepared) {
        List<Map<String, Object>> cast = new ArrayList<>();
        if (prepared != null && prepared.role() != null) {
            cast.add(Preparation.castRow(Preparation.STAGE_PREPARE, "planner", prepared.role()));
        }
        if (prepared != null && prepared.planReview() != null) {
            cast.add(Preparation.castRow(Preparation.STAGE_PLAN_REVIEW, "plan_reviewer", prepared.planReview()));
        }
        return cast;
    }

    private Outcome checkPreparationReadiness(Options options, UserConfig user, Path root, Path requested,
                                              String taskId, String runId, TaskSpec.ResolvedTask measured)
            throws Exception {
        Map<String, Profile> checksByKey = new LinkedHashMap<>();
        Set<String> checkRoles = new LinkedHashSet<>(Preparation.payingRoles(user));
        Set<String> bootstrapRoles = Set.copyOf(checkRoles);
        boolean reviewByRisk = user.policy() != null
                && user.policy().reviewRequiredForRisk().contains(measured.risk());
        if (!options.draftOnly()) {
            for (Workflow.Stage stage : user.policy().workflow().stages()) {
                if (stage.kind() == Workflow.Kind.ROLE
                        && WorkflowAdmission.skipReason(stage, user, measured, reviewByRisk) == null) {
                    checkRoles.add(stage.role());
                }
            }
        }
        // Add per-run overridden choices first so RunReadiness's per-vendor representative check
        // probes the model/profile actually selected for this run ahead of roster defaults.
        addOverriddenReadinessProfile(checksByKey, user, Preparation.STAGE_PREPARE, "planner");
        if (Preparation.reviewsPlans(user)) {
            addOverriddenReadinessProfile(checksByKey, user, Preparation.STAGE_PLAN_REVIEW, "plan_reviewer");
        }
        if (!options.draftOnly() && user.policy() != null && user.policy().workflow() != null) {
            for (Workflow.Stage stage : user.policy().workflow().stages()) {
                if (stage.kind() == Workflow.Kind.ROLE
                        && WorkflowAdmission.skipReason(stage, user, measured, reviewByRisk) == null) {
                    addOverriddenReadinessProfile(checksByKey, user, stage.name(), stage.role());
                }
            }
        }
        for (String role : checkRoles) {
            var spec = user.policy().roles().get(role);
            if (spec != null) {
                for (String name : spec.profiles()) {
                    Profile profile = user.profiles().get(name);
                    if (profile != null && profile.verified() && profile.role().equals(role)) {
                        checksByKey.putIfAbsent(profile.name() + "@" + profile.model() + "@" + profile.effort(), profile);
                    }
                }
            }
        }
        List<Profile> checks = new ArrayList<>(checksByKey.values());
        Map<String, Object> checked = readiness.check(user, root, checks, measured.budget().strictCostCap(),
                progress::line);
        if (!RunReadiness.permitsLaunch(checked, user, processes, override, bootstrapRoles, progress::line)) {
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("ok", false);
            report.put("code", "model_check_failed");
            report.put("model_check", checked);
            report.put("run_id", runId);
            return new Outcome(false, "model_check_failed", requested, root, taskId, report);
        }
        return null;
    }

    private void addOverriddenReadinessProfile(Map<String, Profile> checksByKey, UserConfig user,
                                               String stage, String role) {
        if (override == null || !override.stages().contains(stage) || user == null) return;
        String pinned = override.pinnedProfile(stage);
        Profile base = pinned != null ? user.profiles().get(pinned) : null;
        if (base == null && user.policy() != null && user.policy().roles().containsKey(role)) {
            for (String name : user.policy().roles().get(role).profiles()) {
                Profile candidate = user.profiles().get(name);
                if (candidate != null && candidate.verified() && candidate.role().equals(role)) {
                    base = candidate;
                    break;
                }
            }
        }
        if (base == null || !base.verified() || !base.role().equals(role)) return;
        Profile effective = override.adapt(stage, base, user.profiles(), user);
        if (effective != null && effective.verified() && effective.role().equals(role)) {
            checksByKey.putIfAbsent(effective.name() + "@" + effective.model() + "@" + effective.effort(), effective);
        }
    }

    private Outcome finishDraftOnly(Options options, UserConfig user, Path requested, Path root,
                                    Isolation.Placement placement, TaskDraft.Written drafted, String taskId,
                                    String runId, String scope, String risk, boolean dispatchPlanner,
                                    CallPlan preparationPlan, long preparationCap, Map<String, Object> planReview,
                                    Workspace card) {
        if (card != null) card.state(Workspace.State.WAITING_FOR_HUMAN);
        if (dispatchPlanner && !options.dryRun()) {
            try {
                PlanSnapshot.record(root, runId, drafted.file());
            } catch (java.io.IOException unwritable) {
                LOG.debug("Could not keep the reviewed contract of " + runId, unwritable);
            }
        }
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("ok", true);
        report.put("code", "drafted");
        report.put("next_action", "review_the_contract");
        report.put("prepare", options.prepare());
        report.put("goal", options.goal());
        report.put("task_id", taskId);
        report.put("task_existed", drafted.existed());
        report.put("task_file", drafted.file().toString());
        if (dispatchPlanner) report.put("run_id", runId);
        report.put("project", String.valueOf(requested));
        report.put("worktree", String.valueOf(root));
        report.put("isolated", placement.isolated());
        report.put("scope", scope);
        report.put("risk", risk);
        report.put("lands", false);
        if (options.dryRun()) report.put("dry_run", true);
        if (!pendingPreparationCast.isEmpty()) {
            List<Map<String, Object>> cast = new ArrayList<>();
            for (Map<String, Object> row : pendingPreparationCast) {
                cast.add(new LinkedHashMap<>(row));
            }
            report.put("cast", cast);
        }
        if (!dispatchPlanner && "auto".equals(options.prepare())) {
            String skipReason = drafted.existed() ? "contract_reused" : "planner_not_configured";
            List<Map<String, Object>> skipped = new ArrayList<>();
            skipped.add(Map.of("stage", Preparation.STAGE_PREPARE, "reason", skipReason));
            if (Preparation.reviewsPlans(user)) {
                skipped.add(Map.of("stage", Preparation.STAGE_PLAN_REVIEW, "reason", skipReason));
            }
            report.put("skipped_stages", skipped);
        }
        if (preparationPlan != null) {
            report.put("budget_plan", preparationPlan.toMap(preparationCap, user.policy().repairReserve()));
        }
        if (planReview != null) report.put("plan_review", planReview);
        if (dispatchPlanner) {
            PreparationStopRecorder.attachCorpusVisibility(report, root, runId, user.home());
        }
        progress.blank();
        progress.line("draft " + drafted.file());
        progress.line("      read it, write the browser scenarios this task actually promises, then:");
        progress.line("      cd " + root);
        progress.line("      oseer run " + taskId + " --run-id " + (dispatchPlanner ? runId : "<id>"));
        progress.blank();
        return new Outcome(true, "drafted", requested, root, taskId, report);
    }

    private Outcome runDirectLoop(Options options, UserConfig user, Path requested, Path root,
                                  Isolation.Placement placement, String backend, TaskDraft.Written drafted,
                                  ConfigLoader.Loaded loaded, String taskId, String runId, String scope,
                                  String risk, String isolateFrom, TaskLoop.Preparation preparation,
                                  Map<String, Object> planReview, Workspace card) throws Exception {
        if (card == null) card = board.at(root);
        Path narration = root.resolve(".oseer/runs").resolve(runId).resolve("narration.log");
        TaskLoop.Outcome loop;
        try {
            loop = new TaskLoop(processes)
                    .withTaskRouting(taskRouting)
                    .withReadiness(readiness)
                    .withProgress(Progress.tee(progress, Progress.toFile(narration)))
                    .withWorkspace(card)
                    .withWatch(watch ? narration : null)
                    .withOrcaGate(orcaGate && !options.dryRun())
                    .withPreparation(preparation)
                    .withOverride(override)
                    .run(loaded, user, runId, options.dryRun());
        } catch (EvidenceLedger.RunExistsException duplicate) {
            return fail("run_id_exists", requested, root, taskId, duplicate.getMessage());
        }

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("ok", loop.ok());
        report.put("code", loop.reason());
        report.put("next_action", loop.nextAction());
        report.put("prepare", options.prepare());
        report.put("goal", options.goal());
        report.put("task_id", taskId);
        report.put("task_existed", drafted.existed());
        report.put("run_id", runId);
        report.put("project", String.valueOf(requested));
        report.put("worktree", String.valueOf(root));
        report.put("isolated", placement.isolated());
        report.put("isolation", placement.reason());
        report.put("isolation_backend", backend);
        report.put("worktree_start_ref", isolateFrom);
        report.put("diff_base_ref", loaded.resolved().baseRef());
        report.put("base_refs_differ", !options.baseRef().equals(loaded.resolved().baseRef()));
        report.put("scope", scope);
        report.put("risk", risk);
        report.put("dry_run", options.dryRun());
        if (planReview != null) report.put("plan_review", planReview);
        report.put("summary", String.valueOf(loop.summary()));
        report.put("steps", loop.summaryReport().get("steps"));
        for (String carried : List.of("preexisting_violations", "resolution", "would_stop",
                "routing_warning", "cast", "skipped_stages", "budget_plan")) {
            Object value = loop.summaryReport().get(carried);
            if (value != null) report.put(carried, value);
        }
        if (!pendingPreparationCast.isEmpty()) {
            List<Map<String, Object>> cast = new ArrayList<>(pendingPreparationCast);
            if (report.get("cast") instanceof List<?> rows) {
                for (Object row : rows) {
                    if (row instanceof Map<?, ?> map) {
                        Map<String, Object> copy = new LinkedHashMap<>();
                        map.forEach((key, value) -> copy.put(String.valueOf(key), value));
                        cast.add(copy);
                    }
                }
            }
            report.put("cast", cast);
        }
        // Report the actual skip reason for an auto preparation that did not dispatch a planner:
        // reused existing contract vs no planner configured on a fresh draft.
        if (preparation != null && "auto".equals(preparation.mode()) && !preparation.includedInPlan()) {
            String skipReason = (drafted != null && drafted.existed())
                    ? "contract_reused" : "planner_not_configured";
            List<Map<String, Object>> skipped = new ArrayList<>();
            if (report.get("skipped_stages") instanceof List<?> rows) {
                for (Object row : rows) {
                    if (row instanceof Map<?, ?> map) {
                        Map<String, Object> copy = new LinkedHashMap<>();
                        map.forEach((key, value) -> copy.put(String.valueOf(key), value));
                        skipped.add(copy);
                    }
                }
            }
            skipped.add(Map.of("stage", Preparation.STAGE_PREPARE, "reason", skipReason));
            if (Preparation.reviewsPlans(user)) {
                skipped.add(Map.of("stage", Preparation.STAGE_PLAN_REVIEW, "reason", skipReason));
            }
            report.put("skipped_stages", skipped);
        }
        report.put("decision_path", loop.summaryReport().get("decision_path"));
        report.put("decision_state", loop.summaryReport().get("decision_state"));
        report.put("decision_options", loop.summaryReport().get("decision_options"));
        report.put("approve_with", loop.summaryReport().get("approve_with"));
        for (String key : List.of("corpus_status", "corpus_undelivered", "corpus_reason", "tree_safe_to_delete")) {
            Object value = loop.summaryReport().get(key);
            if (value != null) report.put(key, value);
        }
        report.put("lands", false);
        return new Outcome(loop.ok(), loop.reason(), requested, root, taskId, report);
    }

    private Outcome runWithConductor(Options options, Path requested, Path root,
                                     Isolation.Placement placement, String backend,
                                     TaskDraft.Written drafted, ConfigLoader.Loaded loaded,
                                     String taskId, String runId, String scope, String risk,
                                     String isolateFrom) throws Exception {
        if (options.dryRun()) {
            return fail("conductor_dry_run_unsupported", requested, root, taskId,
                    "use ordinary `oseer do --dry-run`; Conductor exists to present a real human gate");
        }
        TaskLoop.handOver(root, runId, override);
        ConductorBridge.Outcome conductor = new ConductorBridge().run(root, taskId, runId,
                options.autoRejectGates(), Duration.ofHours(24), options.prepare());
        Path summaryFile = root.resolve(".oseer/runs").resolve(runId).resolve("task-run.json");
        Map<String, Object> summary = Files.isRegularFile(summaryFile)
                ? Json.parseObject(Files.readString(summaryFile)) : Map.of();
        HumanDecision decision = new ApprovalStore(root).find(runId).orElse(null);
        String choice = decision == null ? null : decision.decision();
        String code = switch (choice == null ? "" : choice) {
            case "accept" -> "human_accepted";
            case "reject" -> "human_rejected";
            case "abort" -> "human_aborted";
            case "retry" -> "retry_authorized";
            default -> conductor.timedOut() ? "human_gate_timeout" : "conductor_stopped";
        };
        boolean accepted = "accept".equals(choice) && conductor.ok();
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("ok", accepted);
        report.put("code", code);
        report.put("prepare", options.prepare());
        report.put("goal", options.goal());
        report.put("task_id", taskId);
        report.put("task_existed", drafted.existed());
        report.put("run_id", runId);
        report.put("project", String.valueOf(requested));
        report.put("worktree", String.valueOf(root));
        report.put("isolated", placement.isolated());
        report.put("isolation", placement.reason());
        report.put("isolation_backend", backend);
        report.put("worktree_start_ref", isolateFrom);
        report.put("diff_base_ref", loaded.resolved().baseRef());
        report.put("base_refs_differ", !options.baseRef().equals(loaded.resolved().baseRef()));
        report.put("scope", scope);
        report.put("risk", risk);
        report.put("conductor", true);
        report.put("conductor_workflow", String.valueOf(conductor.workflow()));
        report.put("conductor_exit_code", (long) conductor.exitCode());
        report.put("conductor_timed_out", conductor.timedOut());
        report.put("task_summary", summary);
        if (decision != null) report.put("decision", decision.toMap());
        report.put("decision_path", root.resolve(".oseer/runs").resolve(runId)
                .resolve(ApprovalStore.FILE_NAME).toString());
        report.put("lands", false);
        return new Outcome(accepted, code, requested, root, taskId, report);
    }

    private void maybeRaiseDefaultCallCap(Path taskFile, ConfigLoader loader, Path root, String taskId,
                                          UserConfig user, int prepCalls, boolean draftOnly) {
        try {
            TaskSpec.ResolvedTask compiled = loader.load(root, taskId).resolved();
            Workflow wf = compiled.visualQa().agentEvidence()
                    ? user.policy().workflow().forAgentEvidence()
                    : user.policy().workflow();
            boolean reviewByRisk = user.policy().reviewRequired(compiled.risk());
            int workflowRoleStages = 0;
            for (Workflow.Stage stage : wf.stages()) {
                if (stage.kind() == Workflow.Kind.ROLE
                        && WorkflowAdmission.skipReason(stage, user, compiled, reviewByRisk) == null) {
                    workflowRoleStages++;
                }
            }
            CallPlan execPlan = TaskLoop.planFor(wf, user, compiled, List.of());
            int baseNeed = (draftOnly ? 0 : prepCalls) + execPlan.minimumToFinish();
            int repairHeadroom = (compiled.maxFixAttempts() > 0 && !compiled.reviewOnly())
                    ? Math.max(2, workflowRoleStages) : 0;
            long currentCap = compiled.budget().maxRoleRuns();
            if (baseNeed > currentCap
                    || ((compiled.subtasks().size() > 1 || compiled.visualQa().required() || workflowRoleStages >= 4)
                    && (baseNeed + repairHeadroom) > currentCap)) {
                long raised = Math.min(50L, Math.max(baseNeed, baseNeed + repairHeadroom));
                if (raised > currentCap && TaskDraft.applyDefaultCallCap(taskFile, raised)) {
                    progress.line("budget default max_role_runs raised to " + raised
                            + " for this " + baseNeed + "-call chain");
                }
            }
        } catch (Exception ignored) {
            LOG.debug("Ignoring unreadable compiled contract when checking default call cap", ignored);
        }
    }

    /** Records a stop when preparation ends before the writer runs, including a replan. */
    public void recordPreparationStop(Path root, UserConfig user, String taskId, String runId,
                                      Preparation.Outcome prepared, Map<String, Object> report)
            throws Exception {
        PreparationStopRecorder.recordPreparationStop(processes, board, orcaGate,
                root, user, taskId, runId, prepared, report);
    }

    private Outcome fail(String code, Path project, Path worktree, String taskId, String message) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("ok", false);
        report.put("code", code);
        report.put("message", message);
        report.put("next_action", "human_escalation");
        report.put("lands", false);
        if (taskId != null) report.put("task_id", taskId);
        return new Outcome(false, code, project, worktree, taskId, report);
    }
}
