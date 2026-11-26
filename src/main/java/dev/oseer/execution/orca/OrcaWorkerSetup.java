package dev.oseer.execution.orca;

import dev.oseer.config.Profile;
import dev.oseer.core.OseerLog;
import dev.oseer.execution.RoleExecutor;
import dev.oseer.git.GitRepository;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static dev.oseer.execution.orca.OrcaClient.nestedString;
import static dev.oseer.execution.orca.OrcaClient.tail;

/**
 * Handles Orca pre-dispatch verification, prior-worker recovery, worktree contention checks,
 * coordinator terminal acquisition, and Orca Run binding for {@link OrcaExecutor}.
 */
final class OrcaWorkerSetup {

    private static final OseerLog LOG = OseerLog.of(OrcaWorkerSetup.class);
    static final Duration PROBE_TIMEOUT = Duration.ofSeconds(20);

    record PreparedContext(
            OrcaLifecycle lifecycle,
            String workerKey,
            String selector,
            String worktreeId,
            OrcaLifecycle.Worker prior,
            boolean resuming,
            boolean turnPending,
            String fingerprintBefore,
            String coordinatorHandle) {}

    sealed interface SetupResult permits SetupResult.Ready, SetupResult.Failed {
        record Ready(PreparedContext context) implements SetupResult {}
        record Failed(RoleExecutor.Result failure) implements SetupResult {}
    }

    sealed interface RunBinding permits RunBinding.Bound, RunBinding.Failed {
        record Bound(String runId) implements RunBinding {}
        record Failed(RoleExecutor.Result failure) implements RunBinding {}
    }

    private final OrcaClient orca;
    private final OrcaWorkerMonitor workers;
    private final GitRepository git;

    OrcaWorkerSetup(OrcaClient orca, OrcaWorkerMonitor workers, GitRepository git) {
        this.orca = orca;
        this.workers = workers;
        this.git = git;
    }

    SetupResult prepare(RoleExecutor.Request request, long deadline, String mergeBase,
                        Map<String, Object> evidence) throws Exception {
        Profile profile = request.profile();
        String fingerprintBefore = profile.readOnly() ? git.fingerprint(mergeBase) : null;

        OrcaLifecycle lifecycle = new OrcaLifecycle(request.projectRoot(), request.workflowRunId());
        String workerKey = OrcaLifecycle.workerKey(request.role(), request.runId());
        evidence.put("lifecycle_record", "runs/" + request.workflowRunId() + "/" + OrcaLifecycle.FILE_NAME);
        OrcaLifecycle.Snapshot recorded;
        try {
            recorded = lifecycle.read();
        } catch (IOException unreadable) {
            evidence.put("failure", "role_orca_lifecycle_unaccounted");
            evidence.put("lifecycle_error", String.valueOf(unreadable.getMessage()));
            evidence.put("resolution", "Overseer cannot read its own Orca lifecycle record, so it "
                    + "cannot prove no worker is running for this run; inspect "
                    + lifecycle.file() + " and `orca orchestration worker-list --json`");
            return new SetupResult.Failed(OrcaArtifactSettler.fail(
                    "role_orca_lifecycle_unaccounted", evidence, Duration.ZERO, ""));
        }
        OrcaLifecycle.Worker prior = recorded.worker(workerKey).orElse(null);

        Map<String, Object> status = orca.status(request.projectRoot());
        evidence.put("orca_status", status);
        if (!Boolean.TRUE.equals(status.get("available"))) {
            return new SetupResult.Failed(OrcaArtifactSettler.fail("role_orca_unavailable", evidence, Duration.ZERO, ""));
        }
        if (!Boolean.TRUE.equals(status.get("orchestration_contract"))) {
            evidence.put("resolution", "Orca is running but orchestration.contract.v1 is not advertised");
            return new SetupResult.Failed(OrcaArtifactSettler.fail("role_orca_unavailable", evidence, Duration.ZERO, ""));
        }
        if ((profile.model() != null || profile.effort() != null)
                && !Boolean.TRUE.equals(status.get("worker_launch_preferences"))) {
            evidence.put("resolution", "Orca does not advertise orchestration.worker-launch-preferences.v1; "
                    + "update the runtime. Overseer will not drop model or effort overrides");
            return new SetupResult.Failed(OrcaArtifactSettler.fail(
                    "role_orca_launch_unsupported", evidence, Duration.ZERO, ""));
        }

        OrcaClient.Rpc current = orca.invoke(request.projectRoot(), Duration.ofSeconds(15),
                List.of("worktree", "current"));
        evidence.put("worktree_current_ok", current.ok());
        String selector = OrcaSettlement.worktreeSelector(current.envelope());
        if (!current.ok() || selector == null) {
            evidence.put("stderr_tail", tail(current.stderr(), 2000));
            evidence.put("stdout_tail", tail(current.stdout(), 2000));
            evidence.put("resolution", "Overseer does not create worktrees; run this profile from inside "
                    + "an Orca-managed checkout, or use runner: direct");
            return new SetupResult.Failed(OrcaArtifactSettler.fail(
                    "role_orca_no_worktree", evidence, Duration.ZERO, current.stdout()));
        }
        evidence.put("worktree_selector", selector);
        String worktreeId = nestedString(current.result(), "worktree", "id");
        if (worktreeId != null) evidence.put("worktree_id", worktreeId);

        if (prior != null && prior.active()) {
            OrcaClient.Rpc probe = workers.show(request.projectRoot(), prior.dispatchId());
            OrcaRecovery.Assessment recovery = OrcaRecovery.assess(probe.envelope(), prior.dispatchId());
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("dispatch_id", prior.dispatchId());
            report.put("task_id", prior.taskId());
            report.put("verdict", recovery.verdict().name().toLowerCase(Locale.ROOT));
            report.put("reason", recovery.reason());
            report.put("awaiting", prior.awaiting());
            report.put("awaiting_message", prior.awaitingMessage());
            report.put("recorded_at", prior.updatedAt().toString());
            evidence.put("recovered_worker", report);
            switch (recovery.verdict()) {
                case UNCERTAIN -> {
                    evidence.put("resolution", "run " + request.workflowRunId() + " recorded dispatch "
                            + prior.dispatchId() + " as active and Orca cannot say whether it still "
                            + "is (" + recovery.reason() + "). Inspect that dispatch with "
                            + "orchestration worker-show, then fence it with worker-stop or "
                            + "worker-abandon before running this role again");
                    return new SetupResult.Failed(OrcaArtifactSettler.fail("role_orca_lifecycle_unaccounted",
                            evidence, OrcaArtifactSettler.elapsed(deadline, profile), ""));
                }
                case GONE -> {
                    markWorker(lifecycle, workerKey, OrcaLifecycle.State.STOPPED,
                            recovery.reason(), null, evidence);
                    prior = null;
                }
                default -> { }
            }
        }

        boolean resuming = prior != null && prior.active();
        evidence.put("resumed", resuming);
        boolean turnPending = false;
        if (resuming) {
            if (!OrcaLaunch.contract(profile).equals(prior.launchContract())) {
                evidence.put("recorded_launch_contract", prior.launchContract());
                evidence.put("resolution", "The existing worker's launch contract differs or predates contract recording. "
                        + "Restore its original profile or inspect and fence that dispatch before a fresh run");
                return new SetupResult.Failed(OrcaArtifactSettler.fail(
                        "role_orca_launch_contract_changed", evidence, Duration.ZERO, ""));
            }
            OrcaClient.Rpc launchProbe = workers.show(request.projectRoot(), prior.dispatchId());
            OrcaLaunch.Verification verified = OrcaLaunch.verify(profile, launchProbe.envelope());
            evidence.put("launch", verified.evidence());
            if (!launchProbe.ok() || !prior.dispatchId().equals(OrcaSettlement.dispatchId(launchProbe.envelope()))
                    || !prior.taskId().equals(OrcaSettlement.taskId(launchProbe.envelope())) || !verified.ok()) {
                evidence.put("resolution", "Cannot verify the existing dispatch launch options; "
                        + "retained without starting another worker");
                return new SetupResult.Failed(OrcaArtifactSettler.fail(
                        "role_orca_launch_unverified", evidence, Duration.ZERO, ""));
            }
            OrcaArtifactSettler.recordEffortTransmission(profile, evidence);
            if ("start_unknown".equals(OrcaSettlement.workerState(launchProbe.envelope()))) {
                turnPending = true;
                evidence.put("worker_turn", "unobserved");
            }
        }
        if (resuming && profile.readOnly() && prior.readOnlyFingerprint() != null) {
            fingerprintBefore = prior.readOnlyFingerprint();
            evidence.put("read_only_window", "worker_start");
        }

        OrcaClient.Rpc census = orca.invoke(request.projectRoot(), PROBE_TIMEOUT,
                List.of("orchestration", "worker-list"));
        if (!census.ok()) {
            evidence.put("stderr_tail", tail(census.stderr(), 2000));
            evidence.put("resolution", "Orca could not list supervised workers, so Overseer cannot "
                    + "prove this worktree is free; it will not start an agent that may be the "
                    + "second one in the same checkout");
            return new SetupResult.Failed(OrcaArtifactSettler.fail("role_orca_lifecycle_unaccounted",
                    evidence, OrcaArtifactSettler.elapsed(deadline, profile), ""));
        }
        List<OrcaRecovery.LiveWorker> contending = OrcaRecovery.contending(
                OrcaRecovery.liveWorkers(census.envelope()), worktreeId,
                resuming ? prior.dispatchId() : null);
        if (!contending.isEmpty()) {
            OrcaRecovery.LiveWorker holder = contending.get(0);
            evidence.put("contending_workers", contending.stream().map(OrcaRecovery.LiveWorker::toMap).toList());
            evidence.put("resolution", "supervised worker " + holder.dispatchId() + " is still in "
                    + "flight in this worktree, so Overseer will not start a second agent beside it. "
                    + "Let it finish, answer it in Agent Dashboard, or fence it with "
                    + "orchestration worker-stop on that dispatch");
            return new SetupResult.Failed(OrcaArtifactSettler.fail("role_orca_worker_active",
                    evidence, OrcaArtifactSettler.elapsed(deadline, profile), ""));
        }

        String coordinatorHandle = resuming
                ? liveCoordinator(request.projectRoot(), prior.coordinatorHandle(), evidence) : null;
        evidence.put("coordinator_reused", coordinatorHandle != null);
        if (coordinatorHandle == null) {
            OrcaClient.Rpc coordinator = orca.invoke(request.projectRoot(), Duration.ofSeconds(30),
                    List.of("terminal", "create",
                            "--worktree", OrcaArtifactSettler.selectorArgument(selector),
                            "--title", OrcaArtifactSettler.title(
                                    "oseer-coordinator-" + request.role() + "-" + request.task().id())));
            coordinatorHandle = nestedString(coordinator.result(), "terminal", "handle");
            evidence.put("coordinator_create_ok", coordinator.ok());
            if (!coordinator.ok() || coordinatorHandle == null) {
                evidence.put("stderr_tail", tail(coordinator.stderr(), 2000));
                evidence.put("stdout_tail", tail(coordinator.stdout(), 2000));
                evidence.put("resolution", "Orca could not create a coordinator terminal for Overseer");
                return new SetupResult.Failed(OrcaArtifactSettler.fail("role_orca_no_coordinator",
                        evidence, OrcaArtifactSettler.elapsed(deadline, profile), coordinator.stdout()));
            }
        }
        evidence.put("orca_coordinator_handle", coordinatorHandle);
        return new SetupResult.Ready(new PreparedContext(
                lifecycle, workerKey, selector, worktreeId, prior, resuming,
                turnPending, fingerprintBefore, coordinatorHandle));
    }

    RunBinding bindOrcaRun(RoleExecutor.Request request, PreparedContext context, long deadline,
                           Map<String, Object> evidence) throws Exception {
        Profile profile = request.profile();
        String coordinator = context.coordinatorHandle();
        OrcaClient.Rpc[] made = {null};
        OrcaLifecycle.OwnedRun owned;
        try {
            owned = context.lifecycle().orcaRun(() -> {
                made[0] = orca.invoke(request.projectRoot(), Duration.ofSeconds(20),
                        List.of("orchestration", "run-create",
                                "--objective", "oseer " + request.workflowRunId() + ": " + request.task().goal(),
                                "--from", coordinator));
                if (!made[0].ok()) return null;
                String created = nestedString(made[0].result(), "run", "id");
                return created != null ? created
                        : OrcaArtifactSettler.string(OrcaSettlement.first(made[0].result(), "runId", "id", "run_id"));
            });
        } catch (IOException unreadable) {
            evidence.put("lifecycle_error", String.valueOf(unreadable.getMessage()));
            evidence.put("resolution", "Overseer could not read or record which Orca Run this run owns");
            return new RunBinding.Failed(OrcaArtifactSettler.fail("role_orca_no_coordinator",
                    evidence, OrcaArtifactSettler.elapsed(deadline, profile), ""));
        }
        String runId = owned.id();
        OrcaClient.Rpc run = made[0];
        if (made[0] != null) evidence.put("run_create_ok", made[0].ok());
        if (runId != null && !owned.created()) {
            run = orca.invoke(request.projectRoot(), Duration.ofSeconds(20),
                    List.of("orchestration", "run-use", "--id", runId, "--from", coordinator));
            evidence.put("run_use_ok", run.ok());
        }
        evidence.put("orca_run_reused", runId != null && !owned.created());
        if (run == null || !run.ok() || runId == null) {
            evidence.put("stderr_tail", run == null ? "" : tail(run.stderr(), 2000));
            evidence.put("stdout_tail", run == null ? "" : tail(run.stdout(), 2000));
            evidence.put("resolution", "Orca could not bind a Run to Overseer's coordinator terminal");
            return new RunBinding.Failed(OrcaArtifactSettler.fail("role_orca_no_coordinator",
                    evidence, OrcaArtifactSettler.elapsed(deadline, profile), run == null ? "" : run.stdout()));
        }
        evidence.put("orca_run_id", runId);
        return new RunBinding.Bound(runId);
    }

    String liveCoordinator(Path root, String handle, Map<String, Object> evidence) {
        if (handle == null || handle.isBlank()) return null;
        try {
            OrcaClient.Rpc shown = orca.invoke(root, PROBE_TIMEOUT,
                    List.of("terminal", "show", "--terminal", handle));
            if (shown.ok()) return handle;
            evidence.put("coordinator_lost", OrcaSettlement.errorCode(shown.envelope()));
            return null;
        } catch (Exception unreachable) {
            LOG.debug("Coordinator probe failed for terminal " + handle, unreachable);
            evidence.put("coordinator_lost", String.valueOf(unreachable.getMessage()));
            return null;
        }
    }

    void nameWorkerRow(Path root, String dispatchId, RoleExecutor.Request request, Profile profile,
                       Map<String, Object> evidence) {
        if (dispatchId == null) return;
        try {
            OrcaClient.Rpc shown = workers.show(root, dispatchId);
            String terminal = OrcaSettlement.agentTerminalHandle(shown.envelope());
            if (terminal == null) {
                evidence.put("worker_row_named", false);
                return;
            }
            evidence.put("orca_worker_terminal", terminal);
            OrcaClient.Rpc renamed = orca.invoke(root, PROBE_TIMEOUT,
                    List.of("terminal", "rename", "--terminal", terminal,
                            "--title", OrcaArtifactSettler.workerRowTitle(request, profile)));
            evidence.put("worker_row_named", renamed.ok());
        } catch (Exception failure) {
            LOG.debug("Best-effort worker row rename failed for dispatch " + dispatchId, failure);
            evidence.put("worker_row_named", false);
        }
    }

    void recordWorker(OrcaLifecycle lifecycle, OrcaLifecycle.Worker worker, Map<String, Object> evidence) {
        try {
            lifecycle.mutate(OrcaLifecycle.of(snapshot -> snapshot.withWorker(worker)));
        } catch (Exception failure) {
            LOG.debug("Failed to record Orca worker in lifecycle store", failure);
            evidence.put("lifecycle_write_error", String.valueOf(failure.getMessage()));
        }
    }

    void markWorker(OrcaLifecycle lifecycle, String key, OrcaLifecycle.State state,
                    String awaiting, String message, Map<String, Object> evidence) {
        try {
            lifecycle.mutate(OrcaLifecycle.of(snapshot -> snapshot.worker(key)
                    .map(worker -> snapshot.withWorker(worker.at(state, awaiting, message, Instant.now())))
                    .orElse(snapshot)));
        } catch (Exception failure) {
            LOG.debug("Failed to update Orca worker state to " + state, failure);
            evidence.put("lifecycle_write_error", String.valueOf(failure.getMessage()));
        }
    }

    void rebindCoordinator(OrcaLifecycle lifecycle, String key, String handle, Map<String, Object> evidence) {
        try {
            lifecycle.mutate(OrcaLifecycle.of(snapshot -> snapshot.worker(key)
                    .map(worker -> snapshot.withWorker(worker.withCoordinator(handle, Instant.now())))
                    .orElse(snapshot)));
        } catch (Exception failure) {
            LOG.debug("Failed to rebind Orca coordinator handle", failure);
            evidence.put("lifecycle_write_error", String.valueOf(failure.getMessage()));
        }
    }
}
