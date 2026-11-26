package dev.oseer.execution.orca;

import dev.oseer.config.Profile;
import dev.oseer.core.OseerLog;
import dev.oseer.core.Preconditions;
import dev.oseer.dashboard.RoleView;
import dev.oseer.execution.RoleExecutor;
import dev.oseer.git.GitRepository;
import dev.oseer.process.ProcessRunner;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static dev.oseer.execution.orca.OrcaArtifactSettler.elapsed;
import static dev.oseer.execution.orca.OrcaArtifactSettler.fail;
import static dev.oseer.execution.orca.OrcaArtifactSettler.oneLineSpec;
import static dev.oseer.execution.orca.OrcaArtifactSettler.quotaFailure;
import static dev.oseer.execution.orca.OrcaArtifactSettler.recordEffortTransmission;
import static dev.oseer.execution.orca.OrcaArtifactSettler.remaining;
import static dev.oseer.execution.orca.OrcaArtifactSettler.selectorArgument;
import static dev.oseer.execution.orca.OrcaArtifactSettler.string;
import static dev.oseer.execution.orca.OrcaArtifactSettler.title;
import static dev.oseer.execution.orca.OrcaArtifactSettler.workerRowTitle;
import static dev.oseer.execution.orca.OrcaClient.tail;

/**
 * Runs a role through Orca's supervised worker lifecycle.
 *
 * <p>Coordinates pre-dispatch recovery/contention/coordinator setup ({@link OrcaWorkerSetup}),
 * worker start and settlement polling ({@link OrcaWorkerMonitor}), and artifact/read-only
 * settlement ({@link OrcaArtifactSettler}).
 */
public final class OrcaExecutor implements RoleExecutor {

    private static final OseerLog LOG = OseerLog.of(OrcaExecutor.class);
    private static final Duration START_TIMEOUT = Duration.ofMinutes(2);

    private final GitRepository git;
    private final OrcaClient orca;
    private final OrcaWorkerMonitor workers;
    private final OrcaWorkerSetup setup;

    public OrcaExecutor(ProcessRunner processes, GitRepository git) {
        this(new OrcaClient(processes), git);
    }

    public OrcaExecutor(OrcaClient orca, GitRepository git) {
        this.orca = Preconditions.requireNonNull(orca, "orca");
        this.git = Preconditions.requireNonNull(git, "git");
        this.workers = new OrcaWorkerMonitor(orca);
        this.setup = new OrcaWorkerSetup(orca, workers, git);
    }

    @Override
    public Result execute(Request request) throws Exception {
        Preconditions.requireNonNull(request, "request");
        Profile profile = request.profile();
        Map<String, Object> evidence = initialEvidence(request, profile);

        long deadline = System.nanoTime() + Duration.ofMinutes(profile.wallClockMinutes()).toNanos();
        String mergeBase = request.diffBaseCommit() != null
                ? request.diffBaseCommit() : git.mergeBase(request.task().baseRef());

        OrcaWorkerSetup.PreparedContext context;
        switch (setup.prepare(request, deadline, mergeBase, evidence)) {
            case OrcaWorkerSetup.SetupResult.Failed failed -> { return failed.failure(); }
            case OrcaWorkerSetup.SetupResult.Ready ready -> context = ready.context();
        }

        boolean retainCoordinator = false;
        try {
            String runId;
            switch (setup.bindOrcaRun(request, context, deadline, evidence)) {
                case OrcaWorkerSetup.RunBinding.Failed failed -> { return failed.failure(); }
                case OrcaWorkerSetup.RunBinding.Bound bound -> runId = bound.runId();
            }

            StartOutcome start = context.resuming()
                    ? resumeDispatch(context, evidence)
                    : startNewDispatch(request, profile, context, runId, deadline, evidence);
            if (start.retainCoordinator()) retainCoordinator = true;
            if (start.failure() != null) return start.failure();

            OrcaWorkerMonitor.Dispatch dispatch = new OrcaWorkerMonitor.Dispatch(
                    request.projectRoot(), start.taskId(), start.dispatchId(), runId, context.coordinatorHandle());
            OrcaSettlement.Outcome settlement = workers.await(
                    dispatch, () -> remaining(deadline), start.turnPending(), evidence);
            recordSettlementMetadata(settlement, evidence);

            if (OrcaWorkerMonitor.TURN_START_BLOCKED.equals(settlement.reason())) {
                Result blocked = handleTurnStartBlocked(request, profile, context, start.dispatchId(), deadline, evidence);
                if (Boolean.TRUE.equals(evidence.get("coordinator_retained"))) retainCoordinator = true;
                return blocked;
            }
            if (settlement.kind() == OrcaSettlement.Kind.QUESTION) {
                retainCoordinator = true;
                return handleHumanQuestion(context, settlement, deadline, profile, evidence);
            }

            LifecycleAccounting accounting = accountLifecycle(request, context, dispatch, start.dispatchId(),
                    settlement, evidence);
            if (accounting.retainCoordinator()) retainCoordinator = true;

            OrcaClient.Rpc transcript = workers.readTranscript(
                    request.projectRoot(), start.dispatchId(), remaining(deadline));
            return OrcaArtifactSettler.settle(request, git, mergeBase, context.fingerprintBefore(),
                    context.resuming(), accounting.lifecycleAccounted(), accounting.deliveryAccounted(),
                    settlement, transcript, start.startedRpc(), deadline, evidence);
        } catch (Exception uncertain) {
            LOG.warn("Orca lifecycle operation failed after coordinator acquisition", uncertain);
            retainCoordinator = true;
            evidence.put("coordinator_retained", true);
            evidence.put("resolution", "Orca lifecycle operation failed; inspect the recorded dispatch before retry: "
                    + uncertain.getMessage());
            return fail("role_orca_lifecycle_unaccounted", evidence, elapsed(deadline, profile), "");
        } finally {
            if (!retainCoordinator) {
                workers.closeCoordinator(request.projectRoot(), context.coordinatorHandle(), evidence);
            }
        }
    }

    /** What a first-run screen is waiting on, or null when Overseer does not recognise it. */
    public static String blockedOn(String screen) {
        return OrcaWorkerMonitor.blockedOn(screen);
    }

    static String selectorArgument(String selector) {
        return OrcaArtifactSettler.selectorArgument(selector);
    }

    static String workerRowTitle(Request request, Profile profile) {
        return OrcaArtifactSettler.workerRowTitle(request, profile);
    }

    private record StartOutcome(String taskId, String dispatchId, boolean turnPending,
                                OrcaClient.Rpc startedRpc, boolean retainCoordinator, Result failure) {}

    private record LifecycleAccounting(boolean lifecycleAccounted, boolean deliveryAccounted,
                                       boolean retainCoordinator) {}

    private StartOutcome resumeDispatch(OrcaWorkerSetup.PreparedContext context, Map<String, Object> evidence) {
        OrcaLifecycle.Worker prior = context.prior();
        evidence.put("orca_task_id", prior.taskId());
        evidence.put("orca_dispatch_id", prior.dispatchId());
        evidence.put("prompt_delivery", "workspace_file");
        if (!context.coordinatorHandle().equals(prior.coordinatorHandle())) {
            setup.rebindCoordinator(context.lifecycle(), context.workerKey(), context.coordinatorHandle(), evidence);
        }
        return new StartOutcome(prior.taskId(), prior.dispatchId(), context.turnPending(), null, false, null);
    }

    private StartOutcome startNewDispatch(Request request, Profile profile, OrcaWorkerSetup.PreparedContext context,
                                          String runId, long deadline, Map<String, Object> evidence) throws Exception {
        String taskSpec = oneLineSpec(request);
        evidence.put("task_spec", taskSpec);
        evidence.put("prompt_delivery", "workspace_file");
        evidence.put("attachments", request.attachments() == null ? List.of()
                : request.attachments().stream().map(path -> path.toAbsolutePath().toString()).toList());
        if (profile.vision() != null) {
            evidence.put("vision_delivery", profile.vision().delivery());
            evidence.put("vision_verified", profile.hasVerifiedVision());
        }
        List<String> taskArgs = new ArrayList<>(List.of("orchestration", "task-create",
                "--spec", taskSpec,
                "--task-title", workerRowTitle(request, profile),
                "--display-name", title(request.role() + " / " + profile.name() + " / "
                        + profile.model() + " / " + (profile.effort() == null ? "effort inherited" : profile.effort())),
                "--run", runId,
                "--from", context.coordinatorHandle()));
        OrcaClient.Rpc task = orca.invoke(request.projectRoot(), Duration.ofSeconds(20), taskArgs);
        evidence.put("task_create_ok", task.ok());
        String taskId = OrcaSettlement.taskId(task.envelope());
        if (taskId == null) taskId = string(OrcaSettlement.first(task.result(), "id", "taskId"));
        if (!task.ok() || taskId == null) {
            evidence.put("stderr_tail", tail(task.stderr(), 2000));
            evidence.put("stdout_tail", tail(task.stdout(), 2000));
            return new StartOutcome(null, null, false, null, false,
                    fail("role_command_failed", evidence, elapsed(deadline, profile), task.stdout()));
        }
        evidence.put("orca_task_id", taskId);
        RoleView.update(request.runDirectory(), request.evidenceName(), evidence);

        Duration startBudget = remaining(deadline);
        if (startBudget.isZero() || startBudget.isNegative()) {
            evidence.put("resolution", "the role wall-clock expired before worker-start; "
                    + "no dispatch exists to fence");
            return new StartOutcome(taskId, null, false, null, false,
                    fail("role_orca_timeout", evidence, Duration.ofMinutes(profile.wallClockMinutes()), ""));
        }

        List<String> startArgs = new ArrayList<>(List.of("orchestration", "worker-start",
                "--task", taskId,
                "--worktree", selectorArgument(context.selector())));
        startArgs.addAll(OrcaLaunch.arguments(profile));
        startArgs.addAll(List.of("--run", runId, "--from", context.coordinatorHandle(),
                "--timeout-ms", String.valueOf(START_TIMEOUT.toMillis())));

        if (profile.effort() != null) evidence.put("effort_transmission", "unknown");
        OrcaClient.Rpc started = orca.invoke(request.projectRoot(),
                startBudget.compareTo(START_TIMEOUT) < 0 ? startBudget : START_TIMEOUT, startArgs);
        evidence.put("worker_start_ok", started.ok());
        evidence.put("worker_start_ready", OrcaSettlement.startReady(started.envelope()));
        String dispatchId = OrcaSettlement.dispatchId(started.envelope());
        if (dispatchId != null) {
            evidence.put("orca_dispatch_id", dispatchId);
            Instant now = Instant.now();
            setup.recordWorker(context.lifecycle(), new OrcaLifecycle.Worker(
                    context.workerKey(), request.role(), taskId, dispatchId, context.coordinatorHandle(),
                    context.selector(), context.worktreeId(), profile.command(), profile.model(),
                    context.fingerprintBefore(), OrcaLifecycle.State.ACTIVE, null, null,
                    now, now, OrcaLaunch.contract(profile), Map.of()), evidence);
            RoleView.update(request.runDirectory(), request.evidenceName(), evidence);
        }

        boolean ready = started.ok() && OrcaSettlement.startReady(started.envelope());
        boolean unobserved = OrcaSettlement.turnUnobserved(started.envelope());
        String initialTurn = !ready
                ? workers.recordAgentScreen(request.projectRoot(), dispatchId, unobserved, evidence) : null;
        boolean blocked = evidence.get("agent_blocked_on") != null;
        boolean turnPending = false;
        if (!ready && dispatchId != null && !blocked && unobserved) {
            turnPending = initialTurn == null;
            evidence.put("worker_start_state", OrcaSettlement.resultOf(started.envelope()).get("state"));
            evidence.put("worker_start_error", OrcaSettlement.resultOf(started.envelope()).get("lastError"));
            if (turnPending) evidence.put("worker_turn", "unobserved");
        } else if (!ready) {
            boolean fenced = dispatchId != null && workers.stopWorker(request.projectRoot(), dispatchId, evidence);
            if (fenced) {
                setup.markWorker(context.lifecycle(), context.workerKey(), OrcaLifecycle.State.STOPPED,
                        "start_failed", null, evidence);
                if (blocked) evidence.put("vendor_turn_started", false);
            } else {
                evidence.put("coordinator_retained", true);
                evidence.put("resolution", dispatchId == null
                        ? "worker-start did not return a dispatch identity, so Overseer cannot prove "
                                + "that no worker remains active; inspect the retained coordinator"
                        : "worker-start did not become ready and Orca did not confirm fencing the "
                                + "dispatch; inspect orchestration worker-show for dispatch "
                                + dispatchId + " before recovery");
                return new StartOutcome(taskId, dispatchId, false, started, true,
                        fail("role_orca_lifecycle_unaccounted", evidence,
                                elapsed(deadline, profile), started.stdout()));
            }
            Result quota = quotaFailure(profile, started.stdout(), started.stderr(),
                    elapsed(deadline, profile), evidence);
            if (quota != null) return new StartOutcome(taskId, dispatchId, false, started, false, quota);
            evidence.put("stderr_tail", tail(started.stderr(), 2000));
            evidence.put("stdout_tail", tail(started.stdout(), 2000));
            return new StartOutcome(taskId, dispatchId, false, started, false,
                    fail("role_orca_start_failed", evidence, elapsed(deadline, profile), started.stdout()));
        }

        OrcaClient.Rpc launchReceipt = dispatchId == null ? started : workers.show(request.projectRoot(), dispatchId);
        OrcaLaunch.Verification verified = OrcaLaunch.verify(profile, launchReceipt.envelope());
        evidence.put("launch", verified.evidence());
        boolean identityMatches = taskId.equals(OrcaSettlement.taskId(launchReceipt.envelope()))
                && dispatchId != null && dispatchId.equals(OrcaSettlement.dispatchId(launchReceipt.envelope()));
        if (!launchReceipt.ok() || !identityMatches || !verified.ok()) {
            boolean fenced = dispatchId != null && workers.stopWorker(request.projectRoot(), dispatchId, evidence);
            if (fenced) {
                setup.markWorker(context.lifecycle(), context.workerKey(), OrcaLifecycle.State.STOPPED,
                        "launch_unverified", null, evidence);
            }
            String code = fenced ? "role_orca_launch_unverified" : "role_orca_lifecycle_unaccounted";
            evidence.put("resolution", "Orca did not confirm the exact requested launch options. "
                    + "Inspect launch evidence and the dispatch; no result from it is accepted");
            return new StartOutcome(taskId, dispatchId, false, started, !fenced,
                    fail(code, evidence, elapsed(deadline, profile), launchReceipt.stdout()));
        }

        recordEffortTransmission(profile, evidence);
        try {
            context.lifecycle().mutate(OrcaLifecycle.of(snapshot -> snapshot.worker(context.workerKey())
                    .map(worker -> snapshot.withWorker(worker.withLaunch(
                            OrcaLaunch.contract(profile), verified.evidence())))
                    .orElseThrow(() -> new IllegalStateException("started worker is missing from the lifecycle record"))));
        } catch (IOException cannotPersist) {
            evidence.put("resolution", "Launch verified but its durable record could not be written: "
                    + cannotPersist.getMessage());
            return new StartOutcome(taskId, dispatchId, false, started, true,
                    fail("role_orca_lifecycle_unaccounted", evidence, elapsed(deadline, profile), started.stdout()));
        }
        RoleView.update(request.runDirectory(), request.evidenceName(), evidence);
        setup.nameWorkerRow(request.projectRoot(), dispatchId, request, profile, evidence);
        return new StartOutcome(taskId, dispatchId, turnPending, started, false, null);
    }

    private Result handleTurnStartBlocked(Request request, Profile profile, OrcaWorkerSetup.PreparedContext context,
                                          String dispatchId, long deadline, Map<String, Object> evidence)
            throws Exception {
        boolean fenced = workers.stopWorker(request.projectRoot(), dispatchId, evidence);
        if (!fenced) {
            evidence.put("coordinator_retained", true);
            evidence.put("resolution", "the worker's agent is blocked on "
                    + evidence.get("agent_blocked_on") + " and Orca did not confirm fencing "
                    + "dispatch " + dispatchId + "; answer or close it in Orca before recovery");
            return fail("role_orca_lifecycle_unaccounted", evidence, elapsed(deadline, profile), "");
        }
        setup.markWorker(context.lifecycle(), context.workerKey(), OrcaLifecycle.State.STOPPED,
                "start_blocked", null, evidence);
        evidence.put("vendor_turn_started", false);
        return fail("role_orca_start_failed", evidence, elapsed(deadline, profile), "");
    }

    private Result handleHumanQuestion(OrcaWorkerSetup.PreparedContext context, OrcaSettlement.Outcome settlement,
                                       long deadline, Profile profile, Map<String, Object> evidence) {
        evidence.put("coordinator_retained", true);
        if (settlement.reason() != null && settlement.reason().startsWith("agent_wait_")) {
            evidence.put("agent_wait", settlement.payload());
            evidence.put("resolution", "agent_wait_proven".equals(settlement.reason())
                    ? "The role wall-clock expired after Orca's latest exact observation "
                            + "showed a human-input wait. Open the worker under NEEDS YOU in "
                            + "Agent Dashboard; it is intentionally retained"
                    : "Orca last proved a human-input wait but the latest worker observation "
                            + "was unavailable. Inspect the retained worker in Agent Dashboard "
                            + "before recovery");
        } else {
            evidence.put("resolution", "Orca question " + settlement.messageId()
                    + " went unanswered for this role's whole budget. Reply to it with "
                    + "`orca orchestration reply --id " + settlement.messageId() + "`, then "
                    + "run this role again: the dispatch is recorded, so the next invocation "
                    + "attaches to this same worker rather than starting another");
        }
        setup.markWorker(context.lifecycle(), context.workerKey(), OrcaLifecycle.State.ACTIVE,
                "human", settlement.messageId(), evidence);
        return fail("role_human_input_required", evidence, elapsed(deadline, profile), "");
    }

    private LifecycleAccounting accountLifecycle(Request request, OrcaWorkerSetup.PreparedContext context,
                                                 OrcaWorkerMonitor.Dispatch dispatch, String dispatchId,
                                                 OrcaSettlement.Outcome settlement, Map<String, Object> evidence)
            throws Exception {
        boolean retain = false;
        boolean lifecycleAccounted = true;
        boolean terminal = settlement.kind() == OrcaSettlement.Kind.COMPLETED
                || settlement.kind() == OrcaSettlement.Kind.FAILED;
        if (terminal && dispatchId != null) {
            if (workers.releaseWorker(request.projectRoot(), dispatchId, evidence)) {
                setup.markWorker(context.lifecycle(), context.workerKey(), OrcaLifecycle.State.SETTLED,
                        settlement.kind().name().toLowerCase(Locale.ROOT), null, evidence);
            } else {
                lifecycleAccounted = false;
                retain = true;
                evidence.put("coordinator_retained", true);
            }
        } else if (settlement.kind() == OrcaSettlement.Kind.ESCALATED
                || settlement.kind() == OrcaSettlement.Kind.CHECKPOINT
                || settlement.kind() == OrcaSettlement.Kind.UNKNOWN) {
            lifecycleAccounted = dispatchId != null
                    && workers.stopWorker(request.projectRoot(), dispatchId, evidence);
            if (lifecycleAccounted) {
                setup.markWorker(context.lifecycle(), context.workerKey(), OrcaLifecycle.State.STOPPED,
                        settlement.kind().name().toLowerCase(Locale.ROOT), null, evidence);
            } else {
                retain = true;
                evidence.put("coordinator_retained", true);
            }
        }
        boolean deliveryAccounted = lifecycleAccounted
                && workers.acknowledge(dispatch, settlement.deliveryId(), evidence);
        if (!deliveryAccounted) {
            retain = true;
            evidence.put("coordinator_retained", true);
            if (lifecycleAccounted) {
                evidence.put("resolution", "Orca will replay this unacknowledged FIFO delivery; "
                        + "inspect the retained coordinator before another role is dispatched");
            }
        } else {
            evidence.put("delivery_accounted", true);
        }
        return new LifecycleAccounting(lifecycleAccounted, deliveryAccounted, retain);
    }

    private static Map<String, Object> initialEvidence(Request request, Profile profile) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("runner", "orca");
        evidence.put("role", request.role());
        evidence.put("profile", profile.name());
        evidence.put("vendor", profile.vendor());
        evidence.put("model", profile.model());
        evidence.put("effort_requested", profile.effort());
        evidence.put("effort_transmitted", null);
        evidence.put("effort_reported", null);
        evidence.put("effort_delivery", "orca_launch_setting");
        evidence.put("effort_transmission", profile.effort() == null ? "not_requested" : "not_sent");
        evidence.put("effort_verification", "not_reported_by_provider");
        evidence.put("launch_contract", OrcaLaunch.contract(profile));
        evidence.put("read_only", profile.readOnly());
        evidence.put("agent", profile.command());
        return evidence;
    }

    private static void recordSettlementMetadata(OrcaSettlement.Outcome settlement, Map<String, Object> evidence) {
        evidence.put("settlement", settlement.kind().name().toLowerCase(Locale.ROOT));
        evidence.put("settlement_reason", settlement.reason());
        if (settlement.deliveryId() != null) evidence.put("orca_delivery_id", settlement.deliveryId());
        if (settlement.messageId() != null) evidence.put("orca_message_id", settlement.messageId());
        if ("unobserved".equals(evidence.get("worker_turn")) && settlement.type() != null
                && List.of("worker_done", "worker-done", "escalation", "question").contains(settlement.type())) {
            evidence.put("worker_turn", "observed");
            evidence.put("worker_turn_observed_by", settlement.type());
        }
    }
}
