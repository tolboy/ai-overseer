package dev.oseer.cli;

import dev.oseer.approval.HumanDecision;
import dev.oseer.config.ConfigLoader;
import dev.oseer.config.PlannerDraft;
import dev.oseer.config.Profile;
import dev.oseer.config.RunOverride;
import dev.oseer.config.UserConfig;
import dev.oseer.dashboard.DecisionPage;
import dev.oseer.ledger.EvidenceLedger;
import dev.oseer.process.ProcessRunner;
import dev.oseer.run.DoCommand;
import dev.oseer.run.PlanIntent;
import dev.oseer.run.Preparation;
import dev.oseer.run.Progress;
import dev.oseer.run.RunReadiness;
import dev.oseer.run.TaskLoop;
import dev.oseer.run.Workspace;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static dev.oseer.cli.CliOptions.hasFlag;
import static dev.oseer.cli.Continuation.Carried;
import static dev.oseer.cli.Continuation.continuation;
import static dev.oseer.cli.ContinuationClaim.claimContinuation;
import static dev.oseer.cli.ContinuationClaim.continuationRunCreated;
import static dev.oseer.cli.ContinuationClaim.nextRunId;
import static dev.oseer.cli.ContinuationClaim.releaseContinuation;
import static dev.oseer.cli.ContinuationPolicy.advanceWouldRepeat;
import static dev.oseer.cli.RunPresentation.narration;
import static dev.oseer.cli.RunPresentation.narrationFile;
import static dev.oseer.cli.RunPresentation.writeRunReport;

public final class ContinuationCommand {
    private ContinuationCommand() {}

    /** A held supervisor lease means that process will attempt the continuation. */
    static boolean supervisorAlive(Path root, String runId) {
        try (var lock = DecisionPage.supervise(root, runId)) {
            return lock == null;
        } catch (Exception unavailable) {
            return false;
        }
    }

    /**
     * {@code advance}: close this run and start the next id of the same task, carrying
     * writers. Verdicts are not reused — the point of advance is that the operator changed
     * the contract, the scope, or the tree. {@code --no-start} records the decision and
     * prints the command, for a script that wants to launch the run itself.
     */
    public static Map<String, Object> startAdvance(Path root, HumanDecision resolved, String[] args,
                                                   ApproveEnv env) {
        return startAdvance(root, resolved, args, env, false);
    }

    /**
     * A planner that stopped before writing any contract (a vendor at capacity stalled it,
     * measured 2026-12-12) left `replan` nothing to plan on: `oseer run <task>` refused with
     * "task not found" after the decision was already used. The stop records the goal, scope and
     * risk; replan writes the deterministic draft from them, and `--prepare always` plans over it.
     * Only on an explicit replan, so a later `do` with --prepare auto still plans afresh.
     */
    public static void draftForReplan(Path root, HumanDecision resolved) throws Exception {
        draftForReplan(root, resolved, null);
    }

    public static void draftForReplan(Path root, HumanDecision resolved, PlanIntent intent) throws Exception {
        Path task = root.resolve(".oseer/tasks").resolve(resolved.taskId() + ".yaml");
        if (java.nio.file.Files.exists(task)) return;
        Path summary = root.resolve(".oseer/runs").resolve(resolved.runId()).resolve("task-run.json");
        if (!java.nio.file.Files.isRegularFile(summary)) return;
        Map<String, Object> stop = dev.oseer.json.Json.parseObject(java.nio.file.Files.readString(summary));
        if (!(stop.get("goal") instanceof String goal) || goal.isBlank()) {
            throw new IllegalStateException("the plan stopped before any contract and its goal was not recorded; "
                    + "start the plan again from the board");
        }
        Path projectFile = root.resolve(".oseer/project.yaml");
        dev.oseer.config.ProjectConfig project = dev.oseer.config.ProjectConfig.parse(
                java.nio.file.Files.readString(projectFile), projectFile.toString());
        String scope = stop.get("scope") instanceof String s ? s
                : project.scopes().size() == 1 ? project.scopes().keySet().iterator().next() : null;
        String risk = stop.get("risk") instanceof String r ? r : project.defaultRisk();
        if (scope == null) throw new IllegalStateException("the plan stopped before any contract and its scope was not recorded");
        List<String> checks = project.defaultChecks() == null ? List.of()
                : project.checks().getOrDefault(project.defaultChecks(), List.of());
        var drafted = new dev.oseer.config.TaskDraft().write(root, resolved.taskId(), goal, scope, risk, checks.isEmpty());
        // The limits the person set, not the defaults: the replacement contract is what the
        // amendment gate and every later call read their ceilings from.
        if (intent != null) {
            String problem = dev.oseer.config.TaskDraft.applyMode(drafted, intent.mode());
            if (problem == null) problem = dev.oseer.config.TaskDraft.applyBudgets(drafted, intent.maxRoleRuns(), intent.maxCostUsd());
            if (problem != null) {
                java.nio.file.Files.deleteIfExists(drafted.file());
                throw new IllegalStateException("cannot keep the run's limits on the new draft: " + problem);
            }
        }
    }

    /** The goal the stopped run recorded as handed to its planner, else {@code fallback}. */
    static String handedGoal(Path root, String runId, String fallback) {
        Path summary = root.resolve(".oseer/runs").resolve(runId).resolve("task-run.json");
        try {
            if (java.nio.file.Files.isRegularFile(summary)
                    && dev.oseer.json.Json.parseObject(java.nio.file.Files.readString(summary))
                            .get("goal") instanceof String goal && !goal.isBlank()) {
                return goal;
            }
        } catch (Exception unreadable) {
            // The contract's goal is the next best answer.
        }
        return fallback;
    }

    static Map<String, Object> startAdvance(Path root, HumanDecision resolved, String[] args,
                                            ApproveEnv env, boolean waiterObserved) {
        String nextId = nextRunId(root, resolved.runId());
        boolean replan = resolved.kind() == HumanDecision.Kind.PREPARATION
                && "replan".equals(resolved.decision());
        // A preparation stop's `proceed` is the explicit "run writers on this contract".
        // `replan` re-runs preparation; plain failure continuation must not be used for it.
        String prepareMode = replan ? "always" : "off";
        // A judge run's contract sits beside its evidence, where its task id does not find it.
        String contract = dev.oseer.config.ContractRef.selector(root, resolved.runId(), resolved.taskId());
        String command = "oseer run " + contract + " --run-id " + nextId
                + " --continue " + resolved.runId() + " --prepare " + prepareMode;
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("run_id", nextId);
        report.put("continued_from", resolved.runId());
        report.put("prepare", prepareMode);
        boolean noStart = hasFlag(args, "--no-start");
        if (waiterObserved || ((noStart || hasFlag(args, "--start-unless-waiting"))
                && supervisorAlive(root, resolved.runId()))) {
            report.put("started", false);
            report.put("waiter", true);
            report.put("message", "a process is already waiting on this decision and will "
                    + "start the next run; do not start another");
            return report;
        }
        report.put("command", command);
        if (noStart) {
            report.put("started", false);
            return report;
        }
        String unchanged = "advance".equals(resolved.decision()) ? advanceWouldRepeat(root, resolved) : null;
        if (unchanged != null) {
            report.put("started", false);
            report.put("ok", false);
            report.put("code", "advance_would_repeat");
            report.put("message", unchanged);
            return report;
        }
        // Everything that can refuse without dispatching is asked before the answer is
        // consumed: a contract that does not load must not use up the one continuation.
        ConfigLoader.Loaded loaded;
        UserConfig user;
        Carried carried;
        PlanIntent intent;
        RunOverride chosen;
        try {
            // A preparation stop records what was asked: plan only, limits, reviewers, models.
            intent = resolved.kind() == HumanDecision.Kind.PREPARATION ? PlanIntent.recorded(root, resolved.runId()) : null;
            if (replan) draftForReplan(root, resolved, intent);
            loaded = new ConfigLoader().load(root, contract);
            user = RunCommand.reviewers(env.user(), args, root, resolved.runId());
            carried = continuation(root, resolved.runId());
            chosen = (intent == null ? RunOverride.NONE : intent.override()).merged(RunOverride.fromArgs(args));
        } catch (Exception invalid) {
            report.put("started", false);
            report.put("ok", false);
            report.put("code", "advance_start_failed");
            report.put("message", String.valueOf(invalid.getMessage()));
            return report;
        }
        if (replan && env.readiness != null) {
            Set<String> names = new LinkedHashSet<>();
            if (user.policy() != null) for (var spec : user.policy().roles().values()) names.addAll(spec.profiles());
            List<Profile> models = names.stream().map(user.profiles()::get).filter(Objects::nonNull)
                    .filter(Profile::verified).toList();
            try {
                Progress progress = narration(args);
                Map<String, Object> checked = env.readiness.check(
                        user, root, models, loaded.resolved().budget().strictCostCap(), progress::line);
                if (!RunReadiness.permitsLaunch(checked, user, new ProcessRunner(), chosen,
                        Set.copyOf(Preparation.payingRoles(user)), progress::line)) {
                    report.put("started", false); report.put("ok", false);
                    report.put("code", "model_check_failed"); report.put("model_check", checked);
                    return report;
                }
            } catch (Exception failed) {
                report.put("started", false); report.put("ok", false); report.put("code", "model_check_failed");
                return report;
            }
        }
        Map<String, Object> claimed;
        try {
            claimed = claimContinuation(root, resolved.runId(), nextId);
        } catch (Exception unclaimable) {
            report.put("started", false);
            report.put("ok", false);
            report.put("code", "advance_start_failed");
            report.put("message", "could not record which run continues " + resolved.runId() + ": "
                    + unclaimable.getMessage());
            return report;
        }
        if (claimed != null) {
            report.put("started", false);
            report.put("ok", false);
            report.put("code", "continuation_already_started");
            report.put("run_id", claimed.get("run_id"));
            report.put("message", "run " + claimed.get("run_id") + " already continues " + resolved.runId()
                    + (continuationRunCreated(root, String.valueOf(claimed.get("run_id"))) ? ""
                        : ", and the process starting it (pid " + claimed.get("pid") + ") is still alive")
                    + "; one answer starts one run");
            return report;
        }
        try {
            Workspace card = Workspace.guarded(env.observation.forRun(args).at(root));
            Path narration = narrationFile(root, nextId);
            TaskLoop.Preparation preparation = TaskLoop.Preparation.NONE;
            if (replan) {
                // Re-run preparation so writers never receive the objected contract by default.
                String scope = loaded.task().scope().entries().isEmpty()
                        ? null : loaded.task().scope().entries().get(0);
                Map<String, Object> reservation = new LinkedHashMap<>();
                reservation.put("prepare", "always");
                var chainGate = TaskLoop.amendmentGate(root, resolved.runId(), loaded.resolved().budget(),
                        () -> env.clock.nowMillis() * 1_000_000L);
                new EvidenceLedger(root, nextId, user.home())
                        .reserveWorkflowRun(resolved.taskId(), reservation);
                if (!hasFlag(args, "--no-workspace-status")) card.watch(narration, nextId);
                // The goal the person typed, not the contract's: a compiled contract appends the
                // planner's "Deliverable:", so handing that back made the planner's echo of the
                // goal differ and every replan grew the goal again.
                String goal = handedGoal(root, resolved.runId(), loaded.task().goal());
                Preparation.Outcome prepared = new Preparation(new ProcessRunner(),
                        narration(args)).withWorkspace(card)
                        .withOverride(chosen)
                        .withDraftOptions(intent == null ? null : intent.mode(),
                                intent == null ? null : intent.maxRoleRuns(), intent == null ? null : intent.maxCostUsd())
                        .within(chainGate).run(root, loaded.project(), user, resolved.taskId(),
                        nextId, goal, scope, loaded.task().risk(),
                        PlannerDraft.Access.DO_DEFAULT, false);
                if (!prepared.ok()) {
                    Map<String, Object> prepReport = new LinkedHashMap<>();
                    prepReport.put("prepare", "always");
                    prepReport.put("continued_from", resolved.runId());
                    prepReport.put("goal", goal);
                    if (scope != null) prepReport.put("scope", scope);
                    prepReport.put("risk", loaded.task().risk());
                    // Kept across every stop, so the next replan is still on the same terms.
                    if (intent != null) prepReport.put(PlanIntent.KEY, intent.toMap());
                    prepReport.put("preparation_role_runs", (long) prepared.roleRuns());
                    prepReport.put("preparation_cost_usd", prepared.costUsd());
                    prepReport.put("preparation_unpriced", (long) prepared.unpriced());
                    if (prepared.planReview() != null) {
                        prepReport.put("plan_review", prepared.planReview());
                    }
                    if (prepared.written() != null) {
                        prepReport.put("task_file", prepared.written().file().toString());
                    }
                    new DoCommand(new ProcessRunner(), narration(args))
                            .withOrcaGate(!hasFlag(args, "--no-orca-gate"))
                            .recordPreparationStop(root, user, resolved.taskId(), nextId,
                                    prepared, prepReport);
                    report.put("started", true);
                    report.put("ok", false);
                    report.put("reason", prepared.code());
                    report.put("next_action", "human_escalation");
                    report.put("summary_report", prepReport);
                    report.put("report_path", writeRunReport(root, nextId));
                    report.put("preparation_replanned", true);
                    return report;
                }
                new EvidenceLedger(root, nextId, user.home())
                        .markPrepared(prepared.roleRuns(), prepared.costUsd(), prepared.unpriced(),
                                prepared.tokens(), prepared.unmetered(), null);
                preparation = new TaskLoop.Preparation("always", true, prepared.roleRuns(),
                        prepared.costUsd(), prepared.unpriced(), true,
                        prepared.tokens(), prepared.unmetered());
                // Reload: the redraft may have rewritten the contract.
                loaded = new ConfigLoader().load(root, resolved.taskId());
                if (intent != null && intent.draftOnly()) {
                    // A plan-only run ends with the reviewed contract; writers wait for the
                    // person's "Build this plan", whatever answered the replan.
                    dev.oseer.run.PlanSnapshot.record(root, nextId, loaded.taskFile());
                    card.state(Workspace.State.WAITING_FOR_HUMAN);
                    report.put("started", true);
                    report.put("ok", true);
                    report.put("reason", "drafted");
                    report.put("code", "drafted");
                    report.put("next_action", "review_the_contract");
                    report.put("draft_only", true);
                    report.put("task_file", loaded.taskFile().toString());
                    report.put("preparation_replanned", true);
                    return report;
                }
            }
            if (!replan && intent != null && intent.draftOnly()
                    && HumanDecision.Kind.PREPARATION == resolved.kind() && "proceed".equals(resolved.decision())) {
                // Plan mode's "Continue with this plan" accepts the objected plan as the plan; it
                // does not start writers. The person still starts the build with "Build this plan".
                dev.oseer.run.PlanSnapshot.record(root, nextId, loaded.taskFile());
                card.state(Workspace.State.WAITING_FOR_HUMAN);
                report.put("started", true);
                report.put("ok", true);
                report.put("reason", "drafted");
                report.put("code", "drafted");
                report.put("next_action", "review_the_contract");
                report.put("draft_only", true);
                report.put("task_file", loaded.taskFile().toString());
                report.put("accepted_objected_plan", true);
                return report;
            }
            TaskLoop.Outcome outcome = new TaskLoop(new ProcessRunner())
                    .withTaskRouting(env.taskRouting)
                    .withReadiness(env.readiness)
                    .withProgress(Progress.tee(narration(args),
                            Progress.toFile(narration)))
                    .withWorkspace(card)
                    .withWatch(hasFlag(args, "--no-workspace-status") ? null : narration)
                    .withOrcaGate(!hasFlag(args, "--no-orca-gate"))
                    .withOverride(RunOverride.fromArgs(args))
                    .withPreparation(preparation)
                    .run(loaded, user, nextId, false, carried.failover(), carried.continuation());
            report.put("started", true);
            report.put("ok", outcome.ok());
            report.put("reason", outcome.reason());
            report.put("next_action", outcome.nextAction());
            report.put("summary", outcome.summary() == null ? null : outcome.summary().toString());
            report.put("summary_report", outcome.summaryReport());
            report.put("report_path", writeRunReport(root, nextId));
            if (replan) report.put("preparation_replanned", true);
        } catch (Exception failed) {
            report.put("started", false);
            report.put("ok", false);
            report.put("code", "advance_start_failed");
            // A run that reserved its evidence may have paid for something: its claim stands,
            // and it is continued by the printed command. One that did not never dispatched,
            // and the answer is free to be acted on again once the cause is fixed.
            boolean created = continuationRunCreated(root, nextId);
            if (!created) releaseContinuation(root, resolved.runId(), nextId);
            report.put("continuation_released", !created);
            report.put("message", String.valueOf(failed.getMessage())
                    + (created ? "; run " + nextId + " was created, so it keeps the claim: continue it with "
                            + command : "; no run was created, so the answer can be acted on again"));
        }
        return report;
    }
}
