package dev.oseer.cli;

import dev.oseer.config.ConfigLoader;
import dev.oseer.config.RunOverride;
import dev.oseer.config.UserConfig;
import dev.oseer.execution.Isolation;
import dev.oseer.execution.ModelCheck;
import dev.oseer.execution.WorktreeLease;
import dev.oseer.json.Json;
import dev.oseer.ledger.EvidenceLedger;
import dev.oseer.process.ProcessRunner;
import dev.oseer.run.DoCommand;
import dev.oseer.run.Preparation;
import dev.oseer.run.Progress;
import dev.oseer.run.RunIsolation;
import dev.oseer.run.RunReadiness;
import dev.oseer.run.TaskLoop;
import dev.oseer.run.TaskRouting;
import dev.oseer.run.Workspace;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static dev.oseer.cli.ApprovalCommand.waitForPublishedGate;
import static dev.oseer.cli.CliOptions.DEFAULT_DECISION_WAIT_MINUTES;
import static dev.oseer.cli.CliOptions.defaultRunId;
import static dev.oseer.cli.CliOptions.hasFlag;
import static dev.oseer.cli.CliOptions.option;
import static dev.oseer.cli.CliOptions.optionalMinutes;
import static dev.oseer.cli.Continuation.Carried;
import static dev.oseer.cli.Continuation.continuation;
import static dev.oseer.cli.ContinuationCommand.startAdvance;
import static dev.oseer.cli.DecisionSupervisor.decisionPage;
import static dev.oseer.cli.DecisionSupervisor.superviseGates;
import static dev.oseer.cli.GateWait.skippedGateWait;
import static dev.oseer.cli.RunPreflight.recordPreflightFailure;
import static dev.oseer.cli.RunPresentation.narration;
import static dev.oseer.cli.RunPresentation.narrationFile;
import static dev.oseer.cli.RunPresentation.surfaceChain;
import static dev.oseer.cli.RunPresentation.writeRunReport;

final class RunCommand {
    private final RunObservation observation;

    RunCommand(RunObservation observation) {
        this.observation = observation;
    }

    /**
     * The bounded loop. It stops at the human gate and never lands anything: the only two
     * outcomes are {@code human_gate} and {@code human_escalation}.
     *
     * Isolation is the same contract as {@code oseer do}: a worktree, or a refusal, unless
     * {@code --in-place} was explicit.
     */
    int runLoop(String[] args) throws Exception {
        if (args.length < 2) throw new IllegalArgumentException("run requires a task id or YAML path");
        if ("--help".equals(args[1]) || "-h".equals(args[1])) {
            CliHelp.printRun();
            return 0;
        }
        String runId = option(args, "--run-id", defaultRunId());
        boolean dryRun = hasFlag(args, "--dry-run");
        String continueFrom = option(args, "--continue", null);
        String prepare = option(args, "--prepare", null);
        Integer waitForGate = optionalMinutes(args, "--wait-for-gate");
        TaskLoop.Outcome outcome;
        Path root = null;
        RunIsolation.Decision isolation = null;
        try {
            ConfigLoader loader = new ConfigLoader();
            ConfigLoader.Loaded loaded = loader.load(Path.of("."), args[1]);
            Path project = loaded.root();
            ProcessRunner processes = new ProcessRunner();
            isolation = RunIsolation.decide(processes, project, loaded.resolved().id(),
                    new RunIsolation.Request(
                            RunIsolation.parseInPlace(args),
                            RunIsolation.parseIsolation(args),
                            option(args, "--base-ref", "HEAD"),
                            continueFrom));
            Path worktree = isolation.worktree();
            if (isolation.isolated() && !project.equals(worktree)) {
                RunIsolation.seedProjectConfig(project, worktree);
                loaded = loader.load(worktree,
                        RunIsolation.taskFileIn(project, worktree, loaded.taskFile()).toString());
            }
            root = loaded.root();
            // Before setup: a stale preview must not run the project's setup commands, and the
            // dashboard must learn the worktree even when setup then fails in it.
            publishExpectedWorktree(root, dryRun);
            if ("git".equals(isolation.backend()) && "created".equals(isolation.placement().reason())) {
                // The same contract as `oseer do`: a fresh worktree has only what the branch
                // committed, so the project's setup (dependencies, generated files) runs first.
                String failedSetup = RunIsolation.runSetup(processes, narration(args),
                        loaded.project().setup(), root);
                if (failedSetup != null) throw new RunIsolation.SetupFailed(failedSetup);
            }
            UserConfig user = reviewers(UserConfig.load(), args, root, continueFrom);
            Carried carried = continuation(root, continueFrom);
            Workspace card = observation.forRun(args).at(root);
            Path narration = narrationFile(root, runId);
            TaskLoop loop = new TaskLoop(processes)
                    .withTaskRouting(TaskRouting.live())
                    .withReadiness(RunReadiness.live(new ProcessRunner()))
                    .withProgress(Progress.tee(narration(args),
                            Progress.toFile(narration)))
                    .withWorkspace(card)
                    .withWatch(hasFlag(args, "--no-workspace-status") ? null : narration)
                    .withOrcaGate(!dryRun && !hasFlag(args, "--no-orca-gate"))
                    .withOverride(RunOverride.fromArgs(args));
            // Conductor's inner `oseer run` is a new process and cannot see DoCommand's
            // in-memory Preparation. The reservation carries the mode when a planner ran
            // (or when auto skipped and still recorded it); --prepare is the same fact
            // arriving on the command line so a skipped auto is not recorded as off.
            if (prepare != null) {
                loop = loop.withPreparation(new TaskLoop.Preparation(
                        Preparation.parseMode(prepare), false, 0, 0, 0, false));
            }
            outcome = loop.run(loaded, user, runId, dryRun, carried.failover(), carried.continuation());
        } catch (Isolation.IsolationException refused) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", false);
            result.put("reason", refused.code());
            result.put("next_action", "use_in_place_or_fix_isolation");
            result.put("run_id", runId);
            result.put("message", refused.getMessage());
            CliOutput.json(result);
            return 1;
        } catch (WorktreeLease.Refused refused) {
            Map<String, Object> result = new LinkedHashMap<>(refused.report());
            result.put("run_id", runId);
            CliOutput.json(result);
            return 1;
        } catch (EvidenceLedger.RunExistsException duplicate) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", false);
            result.put("reason", "run_id_exists");
            result.put("next_action", "choose_new_run_id");
            result.put("run_id", runId);
            result.put("message", duplicate.getMessage());
            CliOutput.json(result);
            return 1;
        } catch (Exception preflight) {
            // Once isolated, the failure belongs to the worktree the run would have used,
            // not to the checkout the operator started from.
            Path at = root != null ? root : isolation != null ? isolation.worktree() : Path.of(".");
            Path isolatedAt = isolation != null && isolation.isolated() ? isolation.worktree() : null;
            return recordPreflightFailure(at, isolatedAt, args[1], runId, continueFrom, preflight);
        }
        Map<String, Object> result = RunPresentation.runReport(outcome, runId,
                writeRunReport(root != null ? root : Path.of("."), runId));
        if (isolation != null) {
            result.put("worktree", isolation.worktree().toString());
            result.put("isolated", isolation.isolated());
            result.put("isolation", isolation.placement().reason());
            result.put("isolation_backend", isolation.backend());
        }
        if (!dryRun && root != null && !hasFlag(args, "--no-wait-for-gate")) {
            int minutes = waitForGate == null ? DEFAULT_DECISION_WAIT_MINUTES : waitForGate;
            ApproveEnv env = ApproveEnv.realtime().withObservation(observation);
            result.putAll(superviseGates(root, runId, outcome.summaryReport(), args, env,
                    ContinuationCommand::startAdvance, decisionPage(args, minutes, env)));
        } else if (waitForGate != null) {
            // Import only. The wait never starts, retries or continues a run; a missing
            // gate is said, not treated as an answer.
            if (dryRun) {
                result.put("gate_wait", skippedGateWait("dry_run"));
            } else if (root != null) {
                result.putAll(waitForPublishedGate(root, runId, outcome.summaryReport(),
                        waitForGate, ApproveEnv.realtime().withObservation(observation)));
            }
        }
        surfaceChain(result);
        CliOutput.json(result);
        int exit = Boolean.TRUE.equals(result.get("ok")) ? 0 : 1;
        if (result.get("gate_import") instanceof Map<?, ?> imported
                && Boolean.FALSE.equals(imported.get("ok"))) {
            exit = 1;
        }
        return exit;
    }

    /**
     * {@code --reviewers N} (1 to 3) for this run only. A continuation without the flag keeps the
     * count the run it continues used, read from that run's recorded workflow, so answering a
     * decision does not quietly put back a reviewer the person removed.
     */
    static UserConfig reviewers(UserConfig user, String[] args, Path root, String continueFrom) {
        String raw = option(args, "--reviewers", null);
        int count = 0;
        if (raw != null) {
            try {
                count = Integer.parseInt(raw.strip());
            } catch (NumberFormatException invalid) {
                throw new IllegalArgumentException("--reviewers needs a number from 1 to " + dev.oseer.config.Workflow.MAX_REVIEWERS);
            }
            if (count < 1 || count > dev.oseer.config.Workflow.MAX_REVIEWERS) {
                throw new IllegalArgumentException("--reviewers needs a number from 1 to " + dev.oseer.config.Workflow.MAX_REVIEWERS);
            }
        } else if (root != null && continueFrom != null && continueFrom.matches("[A-Za-z0-9._-]{1,120}")) {
            try {
                Path summary = root.resolve(".oseer/runs").resolve(continueFrom).resolve("task-run.json");
                if (java.nio.file.Files.isRegularFile(summary)) {
                    Map<String, Object> recorded = dev.oseer.json.Json.parseObject(java.nio.file.Files.readString(summary));
                    count = UserConfig.reviewersIn(recorded.get("workflow"));
                    // A preparation stop has no workflow yet; it records the count it was asked for.
                    if (count == 0) {
                        dev.oseer.run.PlanIntent intent = dev.oseer.run.PlanIntent.fromSummary(recorded);
                        if (intent != null) count = intent.reviewers();
                    }
                }
            } catch (Exception unreadable) {
                count = 0;
            }
        }
        return count > 0 ? user.withReviewers(count) : user;
    }

    /**
     * Goal plus project. Isolates via Orca, writes a task, runs the loop, stops at the human
     * gate. Never lands.
     */
    int doIntent(String[] args) throws Exception {
        DoCommand.Options options = DoCommand.parse(args);
        UserConfig user = reviewers(UserConfig.load(), args, null, null);
        DoCommand.Outcome outcome = new DoCommand(new ProcessRunner(), narration(args))
                .withTaskRouting(TaskRouting.live())
                .withReadiness(RunReadiness.live(new ProcessRunner()))
                .withWorkspace(observation.forRun(args), !hasFlag(args, "--no-workspace-status"))
                .withOrcaGate(!hasFlag(args, "--no-orca-gate"))
                .withOverride(RunOverride.fromArgs(args))
                .run(options, user);
        Map<String, Object> report = new LinkedHashMap<>(outcome.report());
        Object runId = report.get("run_id");
        if (runId instanceof String id && outcome.worktree() != null) {
            report.put("report_path", writeRunReport(outcome.worktree(), id));
            Path summary = outcome.worktree().resolve(".oseer/runs").resolve(id).resolve("task-run.json");
            if (!options.dryRun() && !options.conductor() && !hasFlag(args, "--no-wait-for-gate")
                    && Files.isRegularFile(summary)) {
                Integer requestedWait = optionalMinutes(args, "--wait-for-gate");
                int minutes = requestedWait == null ? DEFAULT_DECISION_WAIT_MINUTES : requestedWait;
                ApproveEnv env = ApproveEnv.realtime().withObservation(observation);
                report.putAll(superviseGates(outcome.worktree(), id,
                        Json.parseObject(Files.readString(summary)), args, env,
                        ContinuationCommand::startAdvance, decisionPage(args, minutes, env)));
            }
        }
        surfaceChain(report);
        return CliOutput.report(report);
    }

    private static void publishExpectedWorktree(Path root, boolean dryRun) throws Exception {
        String expectedWorktree = System.getenv("OSEER_UI_EXPECTED_WORKTREE");
        if (!dryRun && expectedWorktree != null && !Path.of(expectedWorktree).equals(root.toRealPath())) {
            throw new Isolation.IsolationException("preview_stale",
                    "the checkout has changed since the preview; preview the run again");
        }
        String worktreeFile = System.getenv("OSEER_UI_WORKTREE_FILE");
        if (worktreeFile != null && !worktreeFile.isBlank()) {
            ModelCheck.atomicWrite(Path.of(worktreeFile), root.toRealPath().toString());
        }
    }
}
