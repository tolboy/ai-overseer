package dev.oseer.role;

import dev.oseer.config.ConfigLoader;
import dev.oseer.config.ModelDeveloper;
import dev.oseer.config.Policy;
import dev.oseer.config.Profile;
import dev.oseer.config.RunOverride;
import dev.oseer.config.TaskSpec;
import dev.oseer.config.UserConfig;
import dev.oseer.core.Maps;
import dev.oseer.core.OseerLog;
import dev.oseer.core.Preconditions;
import dev.oseer.dashboard.RoleView;
import dev.oseer.execution.ExecutionActivity;
import dev.oseer.execution.Executors;
import dev.oseer.execution.RoleExecutor;
import dev.oseer.execution.WorktreeLease;
import dev.oseer.git.GitRepository;
import dev.oseer.ledger.CitationCheck;
import dev.oseer.ledger.EvidenceLedger;
import dev.oseer.ledger.Findings;
import dev.oseer.ledger.HomeCorpus;
import dev.oseer.ledger.MeasurementContext;
import dev.oseer.process.ProcessRunner;
import dev.oseer.run.Progress;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

/**
 * Orchestrates one role dispatch from start to finish: resolves which vendor profile fills the
 * role, renders the prompt, enforces dispatch gates and read-only contracts, runs the vendor
 * executor, coordinates quota/vendor-failure failover, and records all evidence.
 *
 * <p>Delegates pin/overlay resolution to {@link RoleAssignments}, failover state and decisions to
 * {@link RoleFailoverCoordinator}, report/artifact persistence to {@link RoleReportBuilder},
 * executable/credential discovery to {@link ExecutableProbe}, and rotation counters to
 * {@link RotationStore}.
 */
public final class RoleRunner {

    private static final OseerLog LOG = OseerLog.of(RoleRunner.class);

    public record Outcome(
            boolean ok,
            String code,
            String role,
            String profile,
            String vendor,
            Map<String, String> rejected,
            Path report,
            Map<String, Object> details) {}

    /**
     * Consulted immediately before each vendor dispatch, and after a failover decision has
     * been taken. Throwing refuses the dispatch.
     */
    @FunctionalInterface
    public interface DispatchGate {
        void requireDispatch();

        default boolean hasRoom() { return true; }

        default Duration wallClockCap() { return null; }

        default void requireRetryWait(long pauseMillis) { }

        default void reserve(Double declaredBound) { }

        default void settleAttempt(Object costUsd, Double declaredBound) { }

        /** With the tokens the attempt reported (input plus output), or null when none. */
        default void settleAttempt(Object costUsd, Double declaredBound, Long tokens) {
            settleAttempt(costUsd, declaredBound);
        }

        default void release() { }
    }

    /** Callback notified once resolution picks a profile, before dispatch begins. */
    @FunctionalInterface
    public interface Occupied {
        void by(String profile, String vendor);
    }

    /** A dispatch that came from no workflow stage: {@code oseer role}, and the visual role. */
    public static final int UNSTAGED = -1;

    private static final DispatchGate ALWAYS = () -> { };
    private static final Occupied NOBODY = (profile, vendor) -> { };

    private final ProcessRunner processes;
    private final RolePrompt prompts;
    private final DispatchGate gate;
    private final String pinnedDiffBase;
    private final String workflowRunId;
    private final Progress progress;
    private final RoleAssignments assignments;
    private final RoleFailoverCoordinator failover;

    private Occupied occupied = NOBODY;
    private Consumer<ExecutionActivity> activity = event -> { };
    private String stageName;
    private LongConsumer sleeper = millis -> {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    };
    private Executors.Factory executors = Executors::forProfile;
    private RoleResolver.Availability availability;
    private Set<String> alreadyReviewed = Set.of();
    private int evidenceDispatch = 1;
    private int nextEvidenceSerial = 1;
    private String evidenceSerialKey;

    public RoleRunner(ProcessRunner processes) {
        this(processes, ALWAYS, null, null);
    }

    public RoleRunner(ProcessRunner processes, DispatchGate gate) {
        this(processes, gate, null, null);
    }

    public RoleRunner(ProcessRunner processes, DispatchGate gate, String pinnedDiffBase) {
        this(processes, gate, pinnedDiffBase, null);
    }

    public RoleRunner(ProcessRunner processes, DispatchGate gate, String pinnedDiffBase,
                      String workflowRunId) {
        this(processes, gate, pinnedDiffBase, workflowRunId, Map.of());
    }

    public RoleRunner(ProcessRunner processes, DispatchGate gate, String pinnedDiffBase,
                      String workflowRunId, Map<String, String> authorizedFailover) {
        this(processes, gate, pinnedDiffBase, workflowRunId, authorizedFailover, Progress.SILENT);
    }

    public RoleRunner(ProcessRunner processes, DispatchGate gate, String pinnedDiffBase,
                      String workflowRunId, Map<String, String> authorizedFailover,
                      Progress progress) {
        this.processes = Preconditions.requireNonNull(processes, "processes");
        this.prompts = new RolePrompt(this.processes);
        this.gate = Preconditions.requireNonNull(gate, "gate");
        this.pinnedDiffBase = pinnedDiffBase;
        this.workflowRunId = workflowRunId;
        this.progress = progress == null ? Progress.SILENT : progress;
        this.assignments = new RoleAssignments();
        this.failover = new RoleFailoverCoordinator(
                authorizedFailover, this.gate, this.progress, this.assignments);
    }

    // ------------------------------------------------------------------ fluent configuration

    public RoleRunner observing(Consumer<ExecutionActivity> sink) {
        this.activity = sink == null ? event -> { } : sink;
        return this;
    }

    /**
     * A second projection listener beside {@link #observing}: the stage heartbeat, so its
     * beat can say when the vendor last moved. Each listener is guarded on its own, so a
     * board that throws does not silence the beat and the other way round.
     */
    public RoleRunner alsoObserving(Consumer<ExecutionActivity> tap) {
        if (tap == null) return this;
        Consumer<ExecutionActivity> first = this.activity;
        this.activity = event -> {
            try { first.accept(event); }
            catch (RuntimeException ignored) { LOG.debug("activity sink failed", ignored); }
            tap.accept(event);
        };
        return this;
    }

    /**
     * Profiles that already reviewed this candidate in an earlier stage of the same role.
     * A second opinion is not the same profile again. Cleared by the caller when the
     * candidate changes.
     */
    public RoleRunner excludingPriorReaders(Set<String> profiles) {
        this.alreadyReviewed = profiles == null || profiles.isEmpty() ? Set.of() : Set.copyOf(profiles);
        return this;
    }

    public RoleRunner withSleeper(LongConsumer sleeper) {
        this.sleeper = sleeper == null ? millis -> { } : sleeper;
        return this;
    }

    public RoleRunner withExecutors(Executors.Factory executors) {
        this.executors = executors == null ? Executors::forProfile : executors;
        return this;
    }

    public RoleRunner atStage(String name) {
        this.stageName = name;
        return this;
    }

    public RoleRunner forDispatch(int dispatch) {
        this.evidenceDispatch = Math.max(1, dispatch);
        return this;
    }

    public RoleRunner excluding(Set<String> profiles) {
        failover.excludeExhausted(profiles);
        return this;
    }

    public RoleRunner honourConfirmedVendorFailure(Map<String, Object> pending) {
        failover.honourConfirmedVendorFailure(pending);
        return this;
    }

    public RoleRunner assignRole(String role, String profile) {
        assignments.assignRole(role, profile);
        return this;
    }

    public RoleRunner pinRoleForRun(String role, String profile) {
        assignments.pinRoleForRun(role, profile);
        return this;
    }

    public RoleRunner assignStage(String stage, String profile) {
        assignments.assignStage(stage, profile);
        return this;
    }

    public RoleRunner pinForRun(String stage, String profile) {
        assignments.pinForRun(stage, profile);
        return this;
    }

    public RoleRunner overlay(RunOverride next) {
        assignments.setOverlay(next);
        return this;
    }

    public RoleRunner availability(RoleResolver.Availability known) {
        this.availability = known;
        return this;
    }

    public RoleRunner occupying(Occupied occupied) {
        this.occupied = occupied == null ? NOBODY : occupied;
        return this;
    }

    // ------------------------------------------------------------------ inspection & preflight

    public Set<String> exhaustedProfiles() {
        return failover.exhaustedProfiles();
    }

    public List<RoleResolver.Candidate> routingCandidates(UserConfig user, String role,
                                                          RoleResolver.Writers writers) {
        return routingCandidates(user, null, role, writers);
    }

    public List<RoleResolver.Candidate> routingCandidates(UserConfig user, String stage, String role,
                                                          RoleResolver.Writers writers) {
        return new RoleResolver().candidates(role, user.policy(), user.profiles(), writers,
                this::available, failover.exhaustedMutable(), Set.of(), failover.unavailableMutable(),
                alreadyReviewed, stage, assignments.overlay(), user);
    }

    public boolean pinnedForRouting(String stage, String role) {
        return assignments.pinFor(stage, role, failover::isUsable) != null;
    }

    public boolean hasAuthorizedFailover(String stage, String role) {
        return failover.hasAuthorizedFailover(stage, role);
    }

    public void excludeForRouting(String profile) {
        failover.excludeForRouting(profile);
    }

    public boolean excludedForRouting(String profile) {
        return failover.isExcludedForRouting(profile);
    }

    public boolean canFill(UserConfig user, String role, String avoidVendor, long rotation) {
        return canFill(user, role, RoleResolver.Writers.of(avoidVendor), rotation);
    }

    public boolean canFill(UserConfig user, String role, RoleResolver.Writers writers, long rotation) {
        return canFill(user, null, role, writers, rotation);
    }

    public Profile peek(Path root, UserConfig user, String stage, String role,
                        RoleResolver.Writers writers, int stagePosition) {
        if (user == null || user.policy() == null || !user.policy().roles().containsKey(role)) return null;
        try {
            RoleResolver.Writers known = writers == null ? RoleResolver.Writers.NONE : writers;
            String pinned = assignments.pinFor(stage, role, failover::isUsable);
            Profile selected = pinned != null
                    ? assignments.resolvePinned(pinned, stage, role, user, known,
                            assignments.pinnedByOperator(stage, role), failover.exclusions(), this::available).selected()
                    : new RoleResolver().resolve(role, user.policy(), user.profiles(), known,
                            stagePosition >= 0 ? stagePosition : RotationStore.nextRotation(root, role, true),
                            this::available, failover.exhaustedMutable(), Set.of(),
                            failover.unavailableMutable(), alreadyReviewed,
                            stage, assignments.overlay(), user).selected();
            return assignments.overlay().adapt(stage, selected, user.profiles(), user);
        } catch (Exception nobody) {
            LOG.debug("peek found no profile for stage=" + stage + " role=" + role, nobody);
            return null;
        }
    }

    public Map<String, String> explainFill(UserConfig user, String stage, String role,
                                           RoleResolver.Writers writers, long rotation) {
        if (user == null || user.policy() == null || !user.policy().roles().containsKey(role)) {
            return Map.of(role, "role_not_configured");
        }
        try {
            resolveWithoutSideEffects(user, stage, role, writers, rotation);
            return null;
        } catch (RoleResolver.Unresolvable nobody) {
            return nobody.rejected();
        } catch (RuntimeException nobody) {
            return Map.of(role, String.valueOf(nobody.getMessage()));
        }
    }

    public boolean canFill(UserConfig user, String stage, String role, RoleResolver.Writers writers,
                           long rotation) {
        if (user == null || user.policy() == null || !user.policy().roles().containsKey(role)) return false;
        try {
            resolveWithoutSideEffects(user, stage, role, writers, rotation);
            return true;
        } catch (RuntimeException nobody) {
            LOG.debug("canFill returned false for stage=" + stage + " role=" + role, nobody);
            return false;
        }
    }

    private void resolveWithoutSideEffects(UserConfig user, String stage, String role,
                                           RoleResolver.Writers writers, long rotation) {
        RoleResolver.Writers known = writers == null ? RoleResolver.Writers.NONE : writers;
        String pinned = assignments.pinFor(stage, role, failover::isUsable);
        if (pinned != null) {
            assignments.resolvePinned(pinned, stage, role, user, known,
                    assignments.pinnedByOperator(stage, role), failover.exclusions(), this::available);
            return;
        }
        new RoleResolver().resolve(role, user.policy(), user.profiles(), known,
                Math.max(0, rotation), this::available, failover.exhaustedMutable(),
                Set.of(), failover.unavailableMutable(), alreadyReviewed,
                stage, assignments.overlay(), user);
    }

    // ------------------------------------------------------------------ execution overloads

    public Outcome run(ConfigLoader.Loaded loaded, UserConfig user, String role, String runId,
                       String implementerVendor, Path contextFile, boolean dryRun) throws Exception {
        return run(loaded, user, role, runId, implementerVendor, contextFile, List.of(), dryRun);
    }

    public Outcome run(ConfigLoader.Loaded loaded, UserConfig user, String role, String runId,
                       String implementerVendor, Path contextFile, boolean dryRun,
                       int stagePosition) throws Exception {
        return run(loaded, user, role, runId, implementerVendor, contextFile, List.of(), dryRun,
                stagePosition);
    }

    public Outcome run(ConfigLoader.Loaded loaded, UserConfig user, String role, String runId,
                       String implementerVendor, Path contextFile, List<Path> attachments,
                       boolean dryRun) throws Exception {
        return run(loaded, user, role, runId, implementerVendor, contextFile, attachments, dryRun,
                UNSTAGED);
    }

    public Outcome run(ConfigLoader.Loaded loaded, UserConfig user, String role, String runId,
                       String implementerVendor, Path contextFile, List<Path> attachments,
                       boolean dryRun, int stagePosition) throws Exception {
        return run(loaded, user, role, runId, RoleResolver.Writers.of(implementerVendor),
                contextFile, attachments, dryRun, stagePosition);
    }

    @SuppressWarnings("try")
    public Outcome run(ConfigLoader.Loaded loaded, UserConfig user, String role, String runId,
                       RoleResolver.Writers writers, Path contextFile, List<Path> attachments,
                       boolean dryRun, int stagePosition) throws Exception {
        Preconditions.requireNonNull(loaded, "loaded");
        Preconditions.requireNonNull(user, "user");
        Preconditions.requireNonBlank(role, "role");
        Preconditions.requireNonBlank(runId, "runId");
        try (WorktreeLease.Scope lease = dryRun ? WorktreeLease.preview()
                : WorktreeLease.acquire(loaded.root(),
                        workflowRunId == null ? runId : workflowRunId)) {
            return runOwned(loaded, user, role, runId, writers, contextFile, attachments, dryRun, stagePosition);
        }
    }

    // ------------------------------------------------------------------ core dispatch loop

    private Outcome runOwned(ConfigLoader.Loaded loaded, UserConfig user, String role, String runId,
                             RoleResolver.Writers writers, Path contextFile, List<Path> attachments,
                             boolean dryRun, int stagePosition) throws Exception {
        RoleResolver.Writers effectiveWriters = writers == null ? RoleResolver.Writers.NONE : writers;
        Policy.RoleSpec spec = requireRoleSpec(user, role);

        Path root = loaded.root();
        GitRepository git = new GitRepository(root, processes);
        EvidenceLedger ledger = new EvidenceLedger(root, runId, user.home());
        TaskSpec.ResolvedTask task = loaded.resolved();
        String roleInvocationId = UUID.randomUUID().toString();
        String mergeBase = pinnedDiffBase != null ? pinnedDiffBase : git.mergeBase(task.baseRef());
        resetEvidenceSerialIfNeeded(role, runId);

        long rotation = RotationStore.rotationFor(root, role, stagePosition, dryRun);
        String fingerprintAtStart = git.fingerprint(mergeBase);
        // A dry run dispatches nobody and restores nothing; it need not read every dirty file.
        GitRepository.WorkingTreeSnapshot baseline = dryRun ? null : git.snapshotWorkingTree();

        List<Map<String, Object>> attempts = new ArrayList<>();
        double spent = 0;
        int rateLimitRetries = 0;
        List<Map<String, Object>> rateLimitPauses = new ArrayList<>();
        List<Map<String, Object>> roleFailovers = new ArrayList<>();

        String stageKey = stageName == null ? role : stageName;
        RoleFailoverCoordinator.DispatchState dispatchState = failover.beginDispatch(stageKey);
        RoleFailoverPolicy failoverPolicy = new RoleFailoverPolicy(user,
                new RoleFailoverPolicy.Stage(role, stageName, effectiveWriters, assignments.overlay(),
                        alreadyReviewed),
                failover.exclusions(), this::available);

        for (int attempt = 1; ; attempt++) {
            String pinned = assignments.pinFor(stageName, role, failover::isUsable);
            RoleResolver.Resolution resolution;
            try {
                resolution = resolveForAttempt(pinned, role, user, effectiveWriters, rotation);
            } catch (RoleResolver.Unresolvable failure) {
                return RoleReportBuilder.unresolved(ledger, role, user, attempts, failure, spent,
                        roleInvocationId, roleFailovers, failover.exhaustedMutable());
            } catch (RuntimeException failure) {
                return RoleReportBuilder.unresolved(ledger, role, user, attempts,
                        new RoleResolver.Unresolvable(String.valueOf(failure.getMessage()), Map.of()),
                        spent, roleInvocationId, roleFailovers, failover.exhaustedMutable());
            }

            Profile chosen = assignments.overlay().adapt(stageName, resolution.selected(), user.profiles(), user);
            AdaptedCheck checked = checkAdaptedProfile(role, chosen, resolution, user, spec, effectiveWriters);
            if (checked.failure() != null) {
                return RoleReportBuilder.unresolved(ledger, role, user, attempts, checked.failure(),
                        spent, roleInvocationId, roleFailovers, failover.exhaustedMutable());
            }
            resolution = checked.resolution();

            Path mcpFile = chosen.mcpConfig() == null ? null : user.resolve(chosen.mcpConfig());
            if (mcpFile != null && !Files.isRegularFile(mcpFile)) {
                return RoleReportBuilder.mcpConfigMissing(ledger, role, chosen, resolution, roleInvocationId);
            }
            Profile profile = mcpFile == null ? chosen
                    : chosen.withMcpConfig(mcpFile.toAbsolutePath().normalize().toString());
            publish(profile);

            if (!profile.readOnly() && !task.authority().workspaceWrite()) {
                return RoleReportBuilder.authorityDenied(ledger, role, profile, resolution, roleInvocationId);
            }

            boolean dirty = !git.fingerprint(mergeBase).equals(fingerprintAtStart);
            boolean restoredToBaseline = false;
            String savedPatch = null;
            if (attempt > 1 && dirty && restoresPartialTree(attempts, user) && baseline != null) {
                // Named after the attempt that left the tree, so a third attempt does not
                // overwrite the second's patch, and attached only when this restore wrote it.
                int previousSerial = nextEvidenceSerial - 1;
                String previous = previousSerial <= 1 ? role : role + ".attempt-" + previousSerial;
                Path patch = ledger.runDirectory().resolve("raw").resolve(previous + ".partial.diff");
                try {
                    git.writeWorkingTreePatch(patch, baseline);
                    savedPatch = "raw/" + previous + ".partial.diff";
                } catch (Exception unreadable) {
                    // The restore is the contract; a missing patch must not leave the dirty tree.
                }
                git.restoreWorkingTree(baseline);
                dirty = false;
                restoredToBaseline = true;
            }
            boolean inheritsUnfinishedWork = attempt > 1 && dirty;
            int evidenceSerial = nextEvidenceSerial++;
            String evidenceName = evidenceSerial <= 1 ? role : role + ".attempt-" + evidenceSerial;
            String reportStem = evidenceDispatch <= 1 ? role : role + ".attempt-" + evidenceDispatch;

            Path evidenceDirectory = ledger.runDirectory().resolve("screenshots");
            if (profile.vision() != null && profile.vision().acquires()) {
                Files.createDirectories(evidenceDirectory);
            }
            RolePrompt.Request promptRequest = new RolePrompt.Request(role, runId, mergeBase, contextFile,
                    inheritsUnfinishedWork, attempts, attachments, evidenceDirectory);
            RolePrompt.Rendered prompt;
            try {
                prompt = prompts.render(loaded, user, profile, promptRequest);
            } catch (RolePrompt.ApiContextUnavailable unavailableContext) {
                return RoleReportBuilder.apiContextUnavailable(ledger, role, profile, resolution, unavailableContext);
            }

            Path promptDirectory = ledger.runDirectory().resolve("prompts");
            Files.createDirectories(promptDirectory);
            Path promptFile = promptDirectory.resolve(evidenceName + ".md");
            Files.writeString(promptFile, prompt.text(), StandardCharsets.UTF_8);

            Map<String, Object> report = RoleReportBuilder.baseReport(
                    runId, workflowRunId, stageName, role, task, user, spec, resolution, profile,
                    pinned, effectiveWriters, rotation, roleInvocationId, prompt, root, promptFile,
                    mergeBase, attachments, attempt, rateLimitPauses);
            if (restoredToBaseline) {
                report.put("restored_to_baseline", true);
                if (savedPatch != null) report.put("partial_diff", savedPatch);
            }

            if (dryRun) {
                if (!profile.readOnly() || "planner".equals(role)) {
                    Profile saved = resolution.selected();
                    String savedVendor = saved == null ? profile.independenceVendor() : saved.independenceVendor();
                    Map<String, Object> dryAttempt = new LinkedHashMap<>();
                    dryAttempt.put("vendor", savedVendor);
                    dev.oseer.config.ModelDeveloper.applyWriterDeveloper(dryAttempt, profile,
                            saved == null ? null : saved.model(), profile.model(), savedVendor, user);
                    if (Boolean.TRUE.equals(dryAttempt.get("developer_unproven"))) {
                        report.put("developer_unproven", true);
                    }
                    if (dryAttempt.get("vendor") instanceof String effective && !effective.isBlank()) {
                        report.put("effective_vendor", effective);
                    }
                    if (dryAttempt.get("overlapping_vendors") instanceof List<?> overlapping && !overlapping.isEmpty()) {
                        report.put("overlapping_vendors", overlapping);
                    }
                }
                return RoleReportBuilder.dryRunOutcome(ledger, role, evidenceName, profile, resolution, report);
            }

            Set<String> connectionVariables = ExecutableProbe.registeredConnectionVariables(user);
            profile = admitAndCapWallClock(root, user, profile, report);
            markRunning(ledger, evidenceName, profile, attempt, report);
            failover.recordConfirmedSwitchIfApplicable(ledger, role, roleInvocationId, dispatchState,
                    profile, roleFailovers);

            Path schemaFile = profile.jsonSchema() == null ? null : user.resolve(profile.jsonSchema());
            var request = new RoleExecutor.Request(runId, workflowRunId == null ? runId : workflowRunId,
                    role, profile, task, mergeBase, root, ledger.runDirectory(), promptFile, schemaFile,
                    prompt.context(), evidenceName, attachments == null ? List.of() : attachments);
            Executed executed = invokeExecutor(git, request, attempt, connectionVariables);
            RoleExecutor.Result result = enforceProcessSettlement(executed.result());
            boolean interrupted = populateResultReport(report, result, executed.interrupted(), git, mergeBase,
                    ledger, evidenceName, inheritsUnfinishedWork, task, role, root, attachments);

            Map<String, Object> attemptRow = RoleAttemptEvidence.receipt(
                    attempt, profile, result, inheritsUnfinishedWork);
            if (!profile.readOnly() || "planner".equals(role)) {
                Profile saved = resolution.selected();
                String savedVendor = saved == null ? profile.independenceVendor() : saved.independenceVendor();
                dev.oseer.config.ModelDeveloper.applyWriterDeveloper(attemptRow, profile,
                        saved == null ? null : saved.model(), profile.model(), savedVendor, user);
            }
            boolean charged = !Boolean.FALSE.equals(result.evidence().get("vendor_turn_started"));
            if (!charged) {
                attemptRow.put("budget_charged", false);
                report.put("budget_charged", false);
            }
            attempts.add(attemptRow);
            if (report.get("cost_usd") instanceof Number number) spent += number.doubleValue();
            RoleAttemptEvidence.journal(ledger, role, roleInvocationId, report, attemptRow);
            if (charged) gate.settleAttempt(report.get("cost_usd"), profile.maxCostUsd(),
                    attemptTokens(attemptRow.get("tokens")));
            else gate.release();

            if (Boolean.FALSE.equals(result.evidence().get("process_tree_settled"))) {
                WorktreeLease.requireRecovery("previous vendor process did not settle");
                report.put("failure", "role_process_unsettled");
                return RoleReportBuilder.persistRoleOutcome(ledger, reportStem, false,
                        "role_process_unsettled", role, profile, resolution, report, attempts,
                        spent, roleFailovers);
            }
            if (interrupted) {
                recordFailoverChain(report, attempts);
                return RoleReportBuilder.persistRoleOutcome(ledger, reportStem, false,
                        (String) report.get("code"), role, profile, resolution, report, attempts, spent, roleFailovers);
            }

            Policy.RateLimitRetry retry = user.policy().rateLimitRetry();
            if ("role_rate_limited".equals(result.code()) && rateLimitRetries < retry.maxAttempts()
                    && gate.hasRoom()) {
                long pause = pauseForRateLimit(result, retry, rateLimitRetries, rateLimitPauses,
                        report, ledger, reportStem, attempts, spent, profile);
                rateLimitRetries++;
                sleeper.accept(pause);
                continue;
            }

            var attemptCtx = new RoleFailoverCoordinator.AttemptContext(
                    ledger, user, spec, role, stageName, reportStem, roleInvocationId, rotation,
                    effectiveWriters, profile, resolution, result, report, attempts, spent, roleFailovers);

            RoleFailoverCoordinator.Action action = new RoleFailoverCoordinator.Action.ContinueToPersist();
            if ("role_quota_exhausted".equals(result.code())) {
                action = failover.handleQuotaFailure(attemptCtx, dispatchState, failoverPolicy);
            } else if (RoleFailoverPolicy.canFailOver(result, profile, Thread.currentThread().isInterrupted())) {
                action = failover.handleVendorFailure(attemptCtx, dispatchState, failoverPolicy);
            }

            switch (action) {
                case RoleFailoverCoordinator.Action.RetryNext ignored -> { continue; }
                case RoleFailoverCoordinator.Action.Stop stop -> { return stop.outcome(); }
                case RoleFailoverCoordinator.Action.ContinueToPersist ignored -> { }
            }

            if (result.ok() && result.artifact() != null) {
                RoleReportBuilder.writeArtifact(ledger, root, role, result.artifact(), report);
            } else if ("role_reported_blocked".equals(result.code()) && result.artifact() != null) {
                report.put("blocked_account", RoleReportBuilder.blockedAccount(result.artifact()));
            }
            boolean outcomeOk = result.ok();
            String outcomeCode = result.code();
            // Verify the reviewer's served model before crediting same_vendor_peer or independent:
            // an alias that resolved at runtime to the writer's exact model (or developer) must
            // not earn peer or independent credit.
            if (profile.readOnly() && attemptRow.get("model_reported") instanceof String reported
                    && !reported.isBlank()) {
                String servedCheck = servedReviewerAssurance(spec, profile, user, effectiveWriters, reported,
                        resolution.assurance());
                if (servedCheck != null && servedCheck.startsWith("refused:")) {
                    String refusal = servedCheck.substring("refused:".length());
                    report.put("independence", RoleResolver.UNPROVEN);
                    report.put("served_model_assurance_refused", refusal);
                    resolution = new RoleResolver.Resolution(
                            resolution.selected(), resolution.rejected(), RoleResolver.UNPROVEN);
                    if (outcomeOk) {
                        outcomeOk = false;
                        outcomeCode = refusal;
                        report.put("failure", refusal);
                        report.put("message", "served reviewer model " + reported
                                + " failed independence check: " + servedCheck);
                    }
                } else if (RoleResolver.UNPROVEN.equals(servedCheck)
                        && !RoleResolver.UNPROVEN.equals(resolution.assurance())) {
                    report.put("independence", RoleResolver.UNPROVEN);
                    resolution = new RoleResolver.Resolution(
                            resolution.selected(), resolution.rejected(), RoleResolver.UNPROVEN);
                }
            }
            recordFailoverChain(report, attempts);
            return RoleReportBuilder.persistRoleOutcome(ledger, reportStem, outcomeOk, outcomeCode,
                    role, profile, resolution, report, attempts, spent, roleFailovers);
        }
    }

    // ------------------------------------------------------------------ step helpers

    private static Policy.RoleSpec requireRoleSpec(UserConfig user, String role) {
        if (user.policy() == null) {
            throw new IllegalStateException("no policy at " + user.home().resolve("policy.yaml")
                    + " — run `oseer setup` to create a starter configuration");
        }
        Policy.RoleSpec spec = user.policy().roles().get(role);
        if (spec == null) {
            throw new IllegalStateException("role '" + role + "' is not configured in "
                    + user.home().resolve("policy.yaml") + "; configured roles: "
                    + user.policy().roles().keySet());
        }
        return spec;
    }

    private void resetEvidenceSerialIfNeeded(String role, String runId) {
        String serialKey = role + "\0" + runId;
        if (!serialKey.equals(evidenceSerialKey)) {
            evidenceSerialKey = serialKey;
            nextEvidenceSerial = 1;
        }
    }

    private RoleResolver.Resolution resolveForAttempt(String pinned, String role, UserConfig user,
                                                      RoleResolver.Writers writers, long rotation) {
        return pinned != null
                ? assignments.resolvePinned(pinned, stageName, role, user, writers,
                        assignments.pinnedByOperator(stageName, role), failover.exclusions(), this::available)
                : new RoleResolver().resolve(role, user.policy(), user.profiles(), writers, rotation,
                        this::available, failover.exhaustedMutable(),
                        failover.vendorFailedMutable(), failover.unavailableMutable(), alreadyReviewed,
                        stageName, assignments.overlay(), user);
    }

    private record AdaptedCheck(RoleResolver.Unresolvable failure, RoleResolver.Resolution resolution) {}

    private AdaptedCheck checkAdaptedProfile(String role, Profile chosen,
                                              RoleResolver.Resolution resolution,
                                              UserConfig user, Policy.RoleSpec spec,
                                              RoleResolver.Writers writers) {
        String overlayProblem = assignments.overlay().problem(
                stageName, resolution.selected(), user.profiles(), user);
        if (overlayProblem != null
                || failover.exhaustedMutable().contains(chosen.name())
                || failover.unavailableMutable().contains(chosen.name())
                || failover.vendorFailedMutable().contains(chosen.name())) {
            String why = overlayProblem != null ? "run_override_unavailable"
                    : failover.exhaustedMutable().contains(chosen.name()) ? "quota_exhausted_this_run"
                    : failover.unavailableMutable().contains(chosen.name()) ? "vendor_unavailable_this_run"
                    : "vendor_failed_this_attempt";
            String message = overlayProblem != null ? overlayProblem
                    : failover.exhaustedMutable().contains(chosen.name())
                    ? "profile exhausted: " + chosen.name()
                    : failover.unavailableMutable().contains(chosen.name())
                    ? "profile unavailable this run: " + chosen.name()
                    : "profile failed this attempt: " + chosen.name();
            return new AdaptedCheck(new RoleResolver.Unresolvable(message, Map.of(chosen.name(), why)),
                    resolution);
        }
        if (!available(chosen)) {
            Map<String, String> rejected = new LinkedHashMap<>(resolution.rejected());
            rejected.put(chosen.name(), "executable_not_found");
            return new AdaptedCheck(new RoleResolver.Unresolvable("no eligible profile for role " + role
                    + ": " + rejected, rejected), resolution);
        }
        // The overlay already refused an unproven or cross-developer model. Recompute
        // assurance from the model that will run, because the saved vendor column did not change.
        if (chosen.readOnly() && resolution.selected() != null && chosen.model() != null
                && !chosen.model().equals(resolution.selected().model())) {
            String developer = ModelDeveloper.of(chosen, chosen.model(), user);
            if (developer == null || ModelDeveloper.ofProfile(chosen) == null) {
                return new AdaptedCheck(new RoleResolver.Unresolvable(
                        "the model developer cannot be proven for " + chosen.model()
                                + " on profile " + chosen.name()
                                + ", so a reviewer override is refused",
                        Map.of(chosen.name(), "model_developer_unproven")), resolution);
            }
            String assurance = RoleResolver.assuranceOf(spec, chosen, user.profiles(), writers, developer, user);
            // Unknown writers stay unproven. That label is what the policy permits; refusing
            // it only because the model was overridden would reject a reading that was allowed.
            if (assurance.startsWith("refused:")) {
                String code = assurance.substring("refused:".length());
                return new AdaptedCheck(new RoleResolver.Unresolvable(
                        "per-run model " + chosen.model() + " on " + chosen.name()
                                + " is not an independent reading: " + assurance,
                        Map.of(chosen.name(), code)), resolution);
            }
            if (!assurance.equals(resolution.assurance())) {
                resolution = new RoleResolver.Resolution(
                        resolution.selected(), resolution.rejected(), assurance);
            }
        }
        return new AdaptedCheck(null, resolution);
    }

    private static String servedReviewerAssurance(Policy.RoleSpec spec, Profile profile, UserConfig user,
                                                  RoleResolver.Writers writers, String modelReported,
                                                  String priorAssurance) {
        if (spec == null || profile == null || !profile.readOnly()
                || modelReported == null || modelReported.isBlank()) {
            return null;
        }
        String reportedDev = ModelDeveloper.of(profile, modelReported, user);
        if (reportedDev != null) {
            String served = RoleResolver.assuranceOf(
                    spec, profile.withModel(modelReported), user.profiles(), writers, reportedDev, user);
            if (served.startsWith("refused:")) return served;
            String savedDev = ModelDeveloper.ofProfile(profile);
            if (savedDev != null && !reportedDev.equals(savedDev)) {
                return RoleResolver.UNPROVEN;
            }
            return served;
        }
        if (RoleResolver.SAME_VENDOR_PEER.equals(priorAssurance)) {
            if (!writers.models().isEmpty()) {
                for (String written : writers.models()) {
                    if (ModelDeveloper.samePeerModel(modelReported, written, profile, user)) {
                        return "refused:peer_same_model_as_writer";
                    }
                }
            } else if (spec.peer() != null) {
                Profile savedWriter = user.profiles().get(spec.peer().implementer());
                if (savedWriter != null && savedWriter.model() != null
                        && ModelDeveloper.samePeerModel(modelReported, savedWriter.model(), profile, user)) {
                    return "refused:peer_same_model_as_writer";
                }
            }
        }
        return null;
    }

    private Profile admitAndCapWallClock(Path root, UserConfig user, Profile profile,
                                         Map<String, Object> report) throws Exception {
        if (!"orca".equals(profile.runner())) {
            WorktreeLease.requireLocalDispatch(root);
        }
        if (user.home() != null) HomeCorpus.requireDispatch(user.home(), root);
        gate.reserve(profile.maxCostUsd());
        gate.requireDispatch();
        Duration cap = gate.wallClockCap();
        if (cap != null && cap.toMinutes() < profile.wallClockMinutes()) {
            report.put("profile_wall_clock_minutes", profile.wallClockMinutes());
            Profile capped = profile.withWallClockMinutes(Math.max(1, cap.toMinutes()));
            report.put("wall_clock_minutes", capped.wallClockMinutes());
            report.put("wall_clock_capped_by", "max_elapsed_minutes");
            return capped;
        }
        return profile;
    }

    private void markRunning(EvidenceLedger ledger, String evidenceName, Profile profile,
                             int attempt, Map<String, Object> report) throws Exception {
        report.put("view_state", "running");
        report.put("controller_pid", ProcessHandle.current().pid());
        report.put("controller_started_at", ProcessHandle.current().info().startInstant()
                .map(Instant::toString).orElse(null));
        RoleView.update(ledger.runDirectory(), evidenceName, report);
        progress.line("      " + profile.name() + "  " + Profile.modelLabel(profile.vendor(), profile.model())
                + (profile.effort() == null ? "" : " effort=" + profile.effort())
                + (attempt > 1 ? "  (vendor attempt " + attempt + ")" : "")
                + "  dispatching, up to " + profile.wallClockMinutes() + " min");
    }

    private record Executed(RoleExecutor.Result result, boolean interrupted) {}

    private Executed invokeExecutor(GitRepository git, RoleExecutor.Request request, int attempt,
                                    Set<String> connectionVariables) throws Exception {
        Profile profile = request.profile();
        RoleExecutor executor = executors.forProfile(
                profile, processes.withoutEnvironment(connectionVariables), git);
        var liveAttempt = new ExecutionActivity.Attempt(stageName, request.role(),
                profile.name(), profile.vendor(), profile.model(), profile.effort(), attempt, request.evidenceName());
        long liveStarted = System.nanoTime();
        Consumer<ExecutionActivity.Update> live = update -> {
            try {
                activity.accept(new ExecutionActivity(liveAttempt, update,
                        (System.nanoTime() - liveStarted) / 1_000_000));
            } catch (RuntimeException failure) {
                LOG.debug("ExecutionActivity sink failed (projection ignored)", failure);
            } catch (Error error) {
                Preconditions.rethrowIfFatal(error);
                LOG.debug("ExecutionActivity sink raised non-fatal error (projection ignored)", error);
            }
        };
        live.accept(ExecutionActivity.Update.of(ExecutionActivity.Kind.DISPATCHING));
        RoleExecutor.Result result = executor.execute(request, live);
        boolean interrupted = Thread.currentThread().isInterrupted();
        if (interrupted) {
            WorktreeLease.deferInterruptUntilRelease();
        }
        live.accept(ExecutionActivity.Update.of(ExecutionActivity.Kind.ATTEMPT_FINISHED));
        return new Executed(result, interrupted);
    }

    private static void recordFailoverChain(Map<String, Object> report, List<Map<String, Object>> attempts) {
        if (attempts.size() > 1) {
            report.put("failed_over_from", attempts.stream()
                    .limit(attempts.size() - 1L)
                    .map(entry -> String.valueOf(entry.get("profile"))).toList());
        }
    }

    private static RoleExecutor.Result enforceProcessSettlement(RoleExecutor.Result result) {
        if (Boolean.FALSE.equals(result.evidence().get("process_tree_settled"))
                && !"role_process_unsettled".equals(result.code())) {
            Map<String, Object> unsettled = new LinkedHashMap<>(result.evidence());
            unsettled.put("adapter_code", result.code());
            unsettled.put("failure", "role_process_unsettled");
            return new RoleExecutor.Result(false, "role_process_unsettled", result.duration(),
                    result.rawOutput(), null, unsettled);
        }
        return result;
    }

    private static boolean populateResultReport(Map<String, Object> report, RoleExecutor.Result result,
                                                boolean postExecuteInterrupted,
                                                GitRepository git, String mergeBase, EvidenceLedger ledger,
                                                String evidenceName, boolean inheritsUnfinishedWork,
                                                TaskSpec.ResolvedTask task, String role, Path root,
                                                List<Path> attachments) throws Exception {
        report.put("dry_run", false);
        report.put("ok", result.ok());
        report.put("code", result.code());
        report.put("duration_millis", result.duration().toMillis());
        report.putAll(result.evidence());
        report.put("measurement_context", MeasurementContext.withReported(
                Maps.copyMap(report.get("measurement_context")), result));
        boolean interrupted = postExecuteInterrupted || Thread.currentThread().isInterrupted();
        if (Thread.currentThread().isInterrupted()) {
            WorktreeLease.deferInterruptUntilRelease();
        }
        try {
            report.put("candidate_fingerprint", git.sourceFingerprint(mergeBase));
        } catch (InterruptedException cancelled) {
            interrupted = true;
            WorktreeLease.deferInterruptUntilRelease();
        } catch (IOException | RuntimeException unreadable) {
            LOG.debug("Could not compute candidate fingerprint after role " + role, unreadable);
        }
        if (interrupted) {
            report.put("ok", false);
            if ("role_api_interrupted".equals(result.code()) || "role_process_unsettled".equals(result.code())) {
                report.put("code", result.code());
            } else {
                report.put("code", "controller_interrupted");
                report.put("message", "The controller was interrupted after the vendor returned.");
            }
            report.put("failure", report.get("code"));
        }
        report.put("view_state", interrupted ? "failed" : result.ok() ? "completed"
                : "role_human_input_required".equals(result.code()) ? "needs_you" : "failed");
        RoleView.update(ledger.runDirectory(), evidenceName, report);
        if (inheritsUnfinishedWork) {
            report.put("inherited_unfinished_work", true);
        }
        if (!interrupted && result.artifact() != null) {
            List<Findings.Finding> found = Findings.adjusted(
                    Findings.of(result.artifact()), task.manualVerification(),
                    task.acceptanceEvidence().recordsRealAcceptance());
            if (!"visual_qa".equals(role)) {
                found = CitationCheck.verify(found, root);
            } else if (attachments != null && !attachments.isEmpty()) {
                found = CitationCheck.verifyVisual(found, root, attachments);
            }
            if (!found.isEmpty()) {
                report.put("findings", found.stream().map(Findings.Finding::toMap).toList());
            }
        }
        return interrupted;
    }

    private long pauseForRateLimit(RoleExecutor.Result result, Policy.RateLimitRetry retry,
                                   int currentRetries, List<Map<String, Object>> rateLimitPauses,
                                   Map<String, Object> report, EvidenceLedger ledger,
                                   String reportStem, List<Map<String, Object>> attempts,
                                   double spent, Profile profile) throws Exception {
        long pause = retryPauseMillis(result.evidence(), retry, currentRetries + 1);
        try {
            gate.requireRetryWait(pause);
        } catch (RuntimeException declined) {
            report.put("rate_limit_retry_declined", Map.of(
                    "attempt", (long) currentRetries + 1,
                    "requested_pause_millis", pause,
                    "reason", String.valueOf(declined.getMessage())));
            report.put("vendor_attempts", attempts);
            report.put("attempts_cost_usd", spent);
            ledger.writeReport("role-" + reportStem, report);
            ledger.append("role_run", report);
            throw declined;
        }
        int nextRetry = currentRetries + 1;
        rateLimitPauses.add(Map.of("attempt", (long) nextRetry,
                "of", retry.maxAttempts(), "paused_millis", pause));
        report.put("rate_limit_retry", List.copyOf(rateLimitPauses));
        progress.line("      " + profile.name() + " was rate limited; waiting "
                + (pause / 1000) + " s, then retrying (" + nextRetry + " of "
                + retry.maxAttempts() + ")");
        return pause;
    }

    private void publish(Profile profile) {
        if (profile == null) return;
        try {
            occupied.by(profile.name(), profile.vendor());
        } catch (RuntimeException notOurProblem) {
            LOG.debug("Occupied callback failed for profile " + profile.name(), notOurProblem);
        } catch (Error error) {
            Preconditions.rethrowIfFatal(error);
            LOG.debug("Occupied callback raised non-fatal error for profile " + profile.name(), error);
        }
    }

    private boolean available(Profile profile) {
        return availability != null ? availability.available(profile) : executableFound(processes, profile);
    }

    // ------------------------------------------------------------------ public static utilities

    public static long retryPauseMillis(Map<String, Object> evidence, Policy.RateLimitRetry retry, int attempt) {
        return RoleFailoverPolicy.retryPauseMillis(evidence, retry, attempt);
    }

    public static boolean executableFound(ProcessRunner processes, Profile profile) {
        return ExecutableProbe.isAvailable(processes, profile);
    }

    /**
     * A timeout or stall left an incomplete tree. The next vendor starts from the snapshot
     * taken at the beginning of this dispatch, unless the operator asked to keep the partial.
     * Quota exhaustion still hands the tree over: that work may already be the product.
     */
    static boolean restoresPartialTree(java.util.List<java.util.Map<String, Object>> attempts,
                                       dev.oseer.config.UserConfig user) {
        if (user != null && user.policy() != null && user.policy().continuePartial()) return false;
        if (attempts == null || attempts.isEmpty()) return false;
        Object code = attempts.get(attempts.size() - 1).get("code");
        return "role_timeout".equals(code) || "role_stalled".equals(code);
    }


    /** Input plus output tokens an attempt reported ({@code total} when given), or null. */
    public static Long attemptTokens(Object body) {
        if (!(body instanceof Map<?, ?> tokens)) return null;
        if (tokens.get("total") instanceof Number total && total.longValue() > 0) return total.longValue();
        long sum = 0;
        boolean any = false;
        for (String key : new String[] {"input", "output"}) {
            if (tokens.get(key) instanceof Number n) { sum += Math.max(0, n.longValue()); any = true; }
        }
        return any ? sum : null;
    }
}
