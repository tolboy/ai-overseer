package dev.oseer.planreview;

import dev.oseer.config.Profile;
import dev.oseer.core.Preconditions;
import dev.oseer.execution.CliCommandBuilder;
import dev.oseer.json.Json;
import dev.oseer.json.JsonFile;
import dev.oseer.process.ProcessRunner;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Minimal dedicated CLI execution adapter for automated {@code oseer plan-review run}.
 *
 * <p>Deliberately bypasses {@code RoleRunner}:
 * <ul>
 *   <li>At most 1 process launch per slot (R1 &le; 1 launch; R1+R2 &le; 3 launches total), with
 *       retries and failover permanently disabled.</li>
 *   <li>Single-flight {@code intent.json} (and {@code intent-author.json} in R2) written
 *       atomically under the run's exclusive {@code .plan-review.lock} <em>before</em> process
 *       start; any crash, timeout, stall, non-zero exit, invalid payload, or strict provenance
 *       failure leaves the slot in {@link PlanReviewEvaluator.Status#HOLD} without auto-retry.</li>
 *   <li>Explicit {@code auth_mode: subscription} env scrubbing via
 *       {@link ProcessRunner#withoutEnvironmentAndOverrides}.</li>
 *   <li>Strict access boundary: {@code isolated-plan} (default) never passes checkout paths to the
 *       child; {@code --allow-repo-read} requires receipts/storage to live outside the checkout.</li>
 * </ul>
 */
public final class PlanReviewCliAdapter {

    public static final Set<String> SUBSCRIPTION_SCRUBBED_API_KEYS = Set.of(
            "OPENAI_API_KEY", "ANTHROPIC_API_KEY", "GEMINI_API_KEY", "GOOGLE_API_KEY", "XAI_API_KEY");

    public static final Set<String> UNSAFE_PERMISSION_FLAGS = Set.of(
            "--dangerously-skip-permissions", "--allow-all-permissions", "--yolo");

    /**
     * The one unsafe flag a plan reviewer may carry: headless agy auto-denies {@code read_file}
     * without it and answers SUCCESS with an empty response, so the bundled
     * {@code agy-plan-review} could never be admitted (L2). It is contained,
     * not trusted: only a read-only direct agy profile, only as the reviewer, only in
     * isolated-plan mode (a temporary working directory, no checkout path in argv), and the
     * checkout is fingerprinted around the call; a moved tree is restored and the answer
     * discarded as {@code role_violated_read_only}. Every other unsafe flag stays refused.
     */
    public static final String CONTAINED_PERMISSION_FLAG = "--dangerously-skip-permissions";

    /** Whether {@code profile} may carry {@link #CONTAINED_PERMISSION_FLAG} as a plan reviewer. */
    public static boolean mayContainPermissionFlag(Profile profile) {
        if (profile == null || !profile.readOnly()) return false;
        if (!"direct".equals(profile.runner()) || profile.harness() != null) return false;
        String command = profile.command() == null ? "" : profile.command().strip();
        // Slash-normalised, so C:\tools\agy.cmd is judged the same on every host, and a
        // root path ("/", "C:\") has an empty name instead of a null one.
        String name = command.replace('\\', '/');
        String base = name.substring(name.lastIndexOf('/') + 1).toLowerCase(java.util.Locale.ROOT);
        return base.matches("agy(?:[.](?:exe|cmd|bat))?")
                && "google".equals(Profile.canonicalVendor(profile.independenceVendor()));
    }

    /**
     * Null when the checkout still matches {@code before}; otherwise the hold message, after
     * restoring it. A failure to compare or restore is still {@code role_violated_read_only}:
     * an unproven tree is not a clean one. An interrupt is set aside while Git runs and put
     * back afterwards, so cancelling the call does not also cancel the repair.
     */
    static String restoreIfMoved(dev.oseer.git.GitRepository checkout,
                                 dev.oseer.git.GitRepository.WorkingTreeSnapshot before) {
        boolean interrupted = Thread.interrupted();
        try {
            if (checkout.matchesSnapshot(before)) return null;
            checkout.restoreWorkingTree(before);
            return "role_violated_read_only: the reviewer changed the checkout while it ran "
                    + "with " + CONTAINED_PERMISSION_FLAG + "; the tree was restored and its answer "
                    + "is discarded";
        } catch (Exception unproven) {
            return "role_violated_read_only: the checkout could not be compared with, or restored to, "
                    + "its state before the reviewer ran with " + CONTAINED_PERMISSION_FLAG + " ("
                    + unproven.getMessage() + "); its answer is discarded";
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /** Whether the profile declares the contained flag (so its call is fingerprinted). */
    public static boolean declaresContainedFlag(Profile profile) {
        if (profile == null) return false;
        for (String arg : profile.args()) {
            if (arg == null) continue;
            String flag = arg.strip().toLowerCase(java.util.Locale.ROOT).split("=", 2)[0];
            if (CONTAINED_PERMISSION_FLAG.equals(flag)) return true;
        }
        return false;
    }

    private static final Set<Path> LOCAL_DISPATCH_LOCKS = ConcurrentHashMap.newKeySet();

    private static final List<String> DOCUMENTED_ENVELOPE_KEYS = List.of(
            "structuredOutput", "structured_output", "result", "response");

    public record RunRequest(
            Path projectRoot,
            Path storeRoot,
            String runId,
            Path planFile,
            String goal,
            String targetScope,
            List<String> extraEvidenceRefs,
            int maxRounds,
            Profile reviewerProfile,
            Profile authorProfile,
            String declaredAuthorVendor,
            boolean allowRepoRead,
            boolean strictProvenance,
            boolean requireSubscriptionAuth,
            Set<String> extraScrubbedEnvVars,
            ProcessRunner processes,
            Instant now,
            Path reviewerLauncher,
            Path authorLauncher) {

        public RunRequest(Path projectRoot, Path storeRoot, String runId, Path planFile,
                          String goal, String targetScope, List<String> extraEvidenceRefs, int maxRounds,
                          Profile reviewerProfile, Profile authorProfile, String declaredAuthorVendor,
                          boolean allowRepoRead, boolean strictProvenance, boolean requireSubscriptionAuth,
                          Set<String> extraScrubbedEnvVars, ProcessRunner processes, Instant now) {
            this(projectRoot, storeRoot, runId, planFile, goal, targetScope, extraEvidenceRefs, maxRounds,
                    reviewerProfile, authorProfile, declaredAuthorVendor, allowRepoRead, strictProvenance,
                    requireSubscriptionAuth, extraScrubbedEnvVars, processes, now, null, null);
        }
    }

    private PlanReviewCliAdapter() {}

    public static PlanReviewStore.OperationResult run(RunRequest request) throws Exception {
        Preconditions.requireNonNull(request, "request");
        PlanReviewBundle.requireValidRunId(request.runId());
        if (request.maxRounds() < 1 || request.maxRounds() > 2) {
            throw new IllegalArgumentException("--max-rounds must be 1 or 2");
        }
        Path projectRoot = request.projectRoot().toAbsolutePath().normalize();
        Path storeRoot = request.storeRoot() == null ? null : request.storeRoot().toAbsolutePath().normalize();
        Instant timestamp = request.now() == null ? Instant.now() : request.now();
        ProcessRunner baseProcesses = request.processes() == null ? new ProcessRunner() : request.processes();

        // 1. Access boundary: --allow-repo-read requires storage/receipts strictly outside checkout.
        if (request.allowRepoRead()) {
            if (storeRoot == null || realPathWithMissingSuffix(storeRoot).startsWith(
                    realPathWithMissingSuffix(projectRoot))) {
                return PlanReviewStore.fail("receipts_inside_checkout",
                        "--allow-repo-read requires --store-dir pointing outside the repository checkout ("
                                + projectRoot + ")", request.runId());
            }
        }

        // 2. Profile safety & eligibility checks BEFORE writing any export or intent.
        PlanReviewStore.OperationResult reviewerCheck = validateCliProfile(
                request.reviewerProfile(), "reviewer", request.requireSubscriptionAuth(), request.runId(),
                request.allowRepoRead());
        if (reviewerCheck != null) return reviewerCheck;

        if (request.authorProfile() != null) {
            PlanReviewStore.OperationResult authorCheck = validateCliProfile(
                    request.authorProfile(), "author", request.requireSubscriptionAuth(), request.runId(),
                    request.allowRepoRead());
            if (authorCheck != null) return authorCheck;
        }

        String effectiveAuthorVendor = resolveAuthorVendor(request.authorProfile(), request.declaredAuthorVendor());
        String revisionVendor = resolveAuthorVendor(request.authorProfile(), null);
        String reviewerVendor = Profile.canonicalVendor(request.reviewerProfile().independenceVendor());
        if (request.strictProvenance()
                && (Objects.equals(effectiveAuthorVendor, reviewerVendor)
                    || (revisionVendor != null && revisionVendor.equals(reviewerVendor)))) {
            return PlanReviewStore.fail("independent_review_unavailable",
                    "strict plan-review requires different vendors for the reviewer and both authors",
                    request.runId());
        }

        Path runDir = PlanReviewStore.resolveRunDir(projectRoot, storeRoot, request.runId());
        Path planReviewDir = runDir.resolve("plan-review");
        Path lockAnchor = planReviewDir.resolve("manifest.json");

        // 3. Export Round 1 if a new plan file was supplied (fails if run-id already exists).
        if (request.planFile() != null) {
            PlanReviewStore.OperationResult exported = PlanReviewStore.exportInto(
                    new PlanReviewStore.ExportRequest(
                            projectRoot, request.runId(), request.planFile(), request.goal(),
                            request.targetScope(), effectiveAuthorVendor, request.extraEvidenceRefs(),
                            request.maxRounds(), timestamp),
                    storeRoot, "cli_auto", PlanReviewBundle.bundledStructuralSchemaBytes());
            if (!exported.ok()) return exported;
        } else if (!Files.exists(planReviewDir)) {
            return PlanReviewStore.fail("run_not_found",
                    "plan-review run not found: " + request.runId(), request.runId());
        }

        try (var guard = tryDispatchLock(planReviewDir)) {
            if (guard == null) {
                return buildHoldOnly(request.runId(), 1, "dispatch_intent_unsettled",
                        "plan-review run is already dispatching");
            }
            return dispatch(request, projectRoot, planReviewDir, lockAnchor, effectiveAuthorVendor,
                    baseProcesses, timestamp);
        }
    }

    // Keep status reads on the short-lived manifest lock. Only dispatch, import and
    // abandon need to be mutually exclusive while an external process is running.
    static DispatchLock tryDispatchLock(Path planReviewDir) throws IOException {
        Path key = planReviewDir.toRealPath().resolve(".dispatch.lock");
        if (!LOCAL_DISPATCH_LOCKS.add(key)) return null;
        FileChannel channel = null;
        boolean acquired = false;
        try {
            channel = FileChannel.open(key, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            FileLock lock = channel.tryLock();
            if (lock == null) return null;
            acquired = true;
            return new DispatchLock(key, channel, lock);
        } finally {
            if (!acquired) {
                try {
                    if (channel != null) channel.close();
                } finally {
                    LOCAL_DISPATCH_LOCKS.remove(key);
                }
            }
        }
    }

    record DispatchLock(Path key, FileChannel channel, FileLock lock) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            try (channel; lock) {
                // The file stays in place so future callers lock the same file.
            } finally {
                LOCAL_DISPATCH_LOCKS.remove(key);
            }
        }
    }

    private static PlanReviewStore.OperationResult dispatch(RunRequest request, Path projectRoot,
            Path planReviewDir, Path lockAnchor, String effectiveAuthorVendor,
            ProcessRunner baseProcesses, Instant timestamp) throws Exception {
        if (request.authorProfile() != null && request.maxRounds() >= 2 && Files.isRegularFile(lockAnchor)) {
            JsonFile.underExclusiveLock(lockAnchor, PlanReviewBundle.LOCK_NAME, () -> {
                PlanReviewStore.markR2Funded(planReviewDir);
                return Boolean.TRUE;
            });
        }

        // 4. Execute Round 1 reviewer slot (single-flight intent -> 1 process launch max -> settle).
        int r1MaxRounds = readMaxRounds(planReviewDir, request.maxRounds());
        boolean r2Funded = request.authorProfile() != null && r1MaxRounds >= 2;
        PlanReviewStore.OperationResult r1Result = executeReviewerRound(
                projectRoot, planReviewDir, lockAnchor, request.runId(), 1, r1MaxRounds, r2Funded,
                request.reviewerProfile(), request.reviewerLauncher(), effectiveAuthorVendor, request.allowRepoRead(),
                request.strictProvenance(), request.extraScrubbedEnvVars(), baseProcesses, timestamp);
        if (!r1Result.ok()) return r1Result;

        String r1Status = String.valueOf(r1Result.report().get("status"));
        if (!PlanReviewEvaluator.Status.RECONCILE_R2.name().equals(r1Status) || !r2Funded) {
            return r1Result;
        }

        // 5. Optional bounded Round 2 reconciliation (launch #2 author, launch #3 pinned R1 reviewer).
        return executeRound2Reconciliation(
                projectRoot, planReviewDir, lockAnchor, request.runId(), r1MaxRounds,
                request.authorProfile(), request.authorLauncher(), request.reviewerProfile(),
                request.reviewerLauncher(), effectiveAuthorVendor,
                request.allowRepoRead(), request.strictProvenance(), request.extraScrubbedEnvVars(),
                baseProcesses, timestamp);
    }

    private static PlanReviewStore.OperationResult validateCliProfile(
            Profile profile, String label, boolean requireSubscriptionAuth, String runId,
            boolean allowRepoRead) {
        if (profile == null) {
            return PlanReviewStore.fail("profile_missing", label + " profile is required", runId);
        }
        boolean direct = "direct".equals(profile.runner()) && profile.harness() == null;
        boolean api = "reviewer".equals(label) && "api".equals(profile.runner())
                && profile.harness() == null && profile.apiConnection() != null;
        if (!direct && !api) {
            return PlanReviewStore.fail("profile_unsupported_runner",
                    label + " profile '" + profile.name()
                            + "' must use runner: direct without a coding harness"
                            + ("reviewer".equals(label) ? ", or runner: api" : ""),
                    runId);
        }
        if (!profile.readOnly()) {
            return PlanReviewStore.fail("judge_not_read_only",
                    label + " profile '" + profile.name() + "' must declare read_only: true", runId);
        }
        if (!profile.verified()) {
            return PlanReviewStore.fail("profile_unverified",
                    label + " profile '" + profile.name() + "' is not verified", runId);
        }
        for (String arg : profile.args()) {
            if (arg == null) continue;
            String trimmed = arg.strip().toLowerCase(Locale.ROOT);
            for (String unsafe : UNSAFE_PERMISSION_FLAGS) {
                if (trimmed.equals(unsafe) || trimmed.startsWith(unsafe + "=")) {
                    if (CONTAINED_PERMISSION_FLAG.equals(unsafe) && "reviewer".equals(label)
                            && mayContainPermissionFlag(profile)) {
                        if (!allowRepoRead) continue;
                        return PlanReviewStore.fail("profile_unsafe_permissions",
                                label + " profile '" + profile.name() + "' declares '" + unsafe
                                        + "', which is contained only in isolated-plan mode; "
                                        + "drop --allow-repo-read", runId);
                    }
                    return PlanReviewStore.fail("profile_unsafe_permissions",
                            label + " profile '" + profile.name() + "' declares unsafe permission flag '"
                                    + unsafe + "' and is excluded from automated plan-review",
                            runId);
                }
            }
        }
        if (requireSubscriptionAuth && (!direct || !profile.isSubscriptionAuth())) {
            return PlanReviewStore.fail("auth_mode_not_subscription",
                    label + " profile '" + profile.name() + "' must declare auth_mode: subscription", runId);
        }
        return null;
    }

    private static String resolveAuthorVendor(Profile authorProfile, String declaredAuthorVendor) {
        if (declaredAuthorVendor != null && !declaredAuthorVendor.isBlank()) {
            return Profile.canonicalVendor(declaredAuthorVendor.strip());
        }
        if (authorProfile != null && authorProfile.independenceVendor() != null
                && !authorProfile.independenceVendor().isBlank()) {
            return Profile.canonicalVendor(authorProfile.independenceVendor());
        }
        return null;
    }

    private static int readMaxRounds(Path planReviewDir, int fallback) {
        Path manifestPath = planReviewDir.resolve("manifest.json");
        if (!Files.isRegularFile(manifestPath)) return fallback;
        try {
            Map<String, Object> manifest = Json.parseObjectStrictUtf8(Files.readAllBytes(manifestPath));
            if (manifest.get("maxRounds") instanceof Number n) return n.intValue();
        } catch (Exception ignored) {
            // Fall back cleanly.
        }
        return fallback;
    }

    private record PreparedDispatch(
            boolean shouldLaunch,
            PlanReviewStore.OperationResult immediateResult,
            CliCommandBuilder.BuiltCommand command,
            Path workDir,
            Path stdoutFile,
            Path stderrFile,
            String authModeLabel,
            Set<String> scrubbedVars) {}

    private static PlanReviewStore.OperationResult executeReviewerRound(
            Path projectRoot, Path planReviewDir, Path lockAnchor, String runId,
            int round, int maxRounds, boolean r2EnabledAndFunded,
            Profile reviewerProfile, Path reviewerLauncher, String authorVendor, boolean allowRepoRead,
            boolean strictProvenance, Set<String> extraScrubbedEnvVars,
            ProcessRunner baseProcesses, Instant timestamp) throws Exception {
        Path roundDir = planReviewDir.resolve("round-" + round);

        // The contained flag is only contained by a checkout fingerprint. A checkout that
        // cannot be fingerprinted (no repository, no HEAD) is refused here, before intent.json
        // exists, so the refusal does not leave the slot held as an unsettled dispatch.
        if (declaresContainedFlag(reviewerProfile)) {
            try {
                new dev.oseer.git.GitRepository(projectRoot, baseProcesses).snapshotWorkingTree();
            } catch (IOException noFingerprint) {
                return PlanReviewStore.fail("checkout_unfingerprintable", "'" + CONTAINED_PERMISSION_FLAG
                        + "' is contained by a checkout fingerprint, and " + projectRoot
                        + " cannot be fingerprinted (" + noFingerprint.getMessage() + "); not launched", runId);
            }
        }

        // Phase 1: Single-flight check + atomic intent.json creation under lock.
        PreparedDispatch prepared = JsonFile.underExclusiveLock(lockAnchor, PlanReviewBundle.LOCK_NAME, () -> {
            PlanReviewStore.LoadedExport loaded = PlanReviewStore.loadVerifiedExport(roundDir, runId);
            if (!loaded.ok()) {
                return new PreparedDispatch(false,
                        PlanReviewStore.fail(loaded.errorCode(), loaded.errorMessage(), runId),
                        null, null, null, null, null, Set.of());
            }

            PlanReviewStore.quarantineUnsealedReceipts(roundDir);
            List<Map<String, Object>> existingReceipts = PlanReviewStore.loadAcceptedReceipts(roundDir);
            List<Map<String, Object>> diagnostics = PlanReviewStore.loadDiagnostics(roundDir);

            // Already settled with terminal receipt(s): never launch again.
            if (!existingReceipts.isEmpty()) {
                if (strictProvenance && existingReceipts.stream().anyMatch(
                        receipt -> !"verified_independent".equals(receipt.get("provenanceStatus")))) {
                    return new PreparedDispatch(false,
                            buildHoldOnly(runId, round, "strict_provenance_unproven",
                                    "saved review has no verified independent model provenance"),
                            null, null, null, null, null, Set.of());
                }
                PlanReviewEvaluator.Evaluation eval = PlanReviewEvaluator.evaluate(
                        new PlanReviewEvaluator.Input(true, false, existingReceipts, diagnostics.size(),
                                round, maxRounds, r2EnabledAndFunded));
                PlanReviewStore.BriefPaths briefs = PlanReviewStore.writeBriefs(
                        roundDir, runId, round, loaded.contextManifest(), loaded.assignment(),
                        loaded.origin(), eval, existingReceipts, diagnostics);
                return new PreparedDispatch(false,
                        buildOutcome(!eval.conflict(), eval.conflict() ? "receipt_conflict" : "already_reviewed",
                                eval.conflict() ? "conflicting receipts exist for round " + round : null,
                                runId, round, eval, existingReceipts, briefs, modelReport(existingReceipts, roundDir, round)),
                        null, null, null, null, null, Set.of());
            }

            // Unsettled intent without terminal receipt: stay in HOLD, never auto-retry.
            Path intentPath = roundDir.resolve(PlanReviewBundle.INTENT_FILE);
            if (Files.isRegularFile(intentPath)) {
                PlanReviewEvaluator.Evaluation holdEval = PlanReviewEvaluator.evaluate(
                        new PlanReviewEvaluator.Input(true, true, List.of(), diagnostics.size(),
                                round, maxRounds, r2EnabledAndFunded));
                PlanReviewStore.BriefPaths briefs = PlanReviewStore.writeBriefs(
                        roundDir, runId, round, loaded.contextManifest(), loaded.assignment(),
                        loaded.origin(), holdEval, List.of(), diagnostics);
                return new PreparedDispatch(false,
                        buildOutcome(false, "dispatch_intent_unsettled",
                                "round " + round + " already has an unsettled dispatch intent; holding without retry",
                                runId, round, holdEval, List.of(), briefs, null),
                        null, null, null, null, null, Set.of());
            }

            Path dispatchDir = roundDir.resolve("dispatch");
            Files.createDirectories(dispatchDir);
            boolean apiReviewer = "api".equals(reviewerProfile.runner());
            Path workDir = apiReviewer ? null : isolatedWorkDirectory(allowRepoRead, projectRoot);
            Path promptFile = apiReviewer ? roundDir.resolve("prompt.md")
                    : stageIsolatedInputs(workDir, roundDir.resolve("prompt.md"),
                    roundDir.resolve("schema.json"), allowRepoRead);
            Path schemaFile = apiReviewer || allowRepoRead
                    ? roundDir.resolve("schema.json") : workDir.resolve("schema.json");

            CliCommandBuilder.BuiltCommand built = null;
            if (apiReviewer) {
                // One HTTP completion. No CLI argv and no checkout path.
            } else {
            try {
                built = CliCommandBuilder.buildStandalone(new CliCommandBuilder.StandaloneRequest(
                        reviewerProfile,
                        workDir,
                        promptFile,
                        schemaFile,
                        allowRepoRead ? projectRoot : null,
                        allowRepoRead ? dispatchDir : workDir,
                        runId,
                        PlanReviewBundle.DECISION_ID), reviewerLauncher, reviewArguments(reviewerProfile, reviewerLauncher));
            } catch (Exception buildFailed) {
                deleteEphemeralWorkDir(workDir);
                return new PreparedDispatch(false,
                        PlanReviewStore.fail("cli_command_build_failed",
                                "failed to build CLI command: " + buildFailed.getMessage(), runId),
                        null, null, null, null, null, Set.of());
            }
            if (!built.deliverable()) {
                deleteEphemeralWorkDir(workDir);
                return new PreparedDispatch(false,
                        PlanReviewStore.fail("cli_command_undeliverable",
                                "CLI command is not deliverable on this OS: "
                                        + built.deliverabilityCheck().get("undeliverable_arguments"),
                                runId),
                        null, null, null, null, null, Set.of());
            }
            }

            Set<String> scrubbed = scrubbedEnvFor(reviewerProfile, extraScrubbedEnvVars);
            String authModeLabel = reviewerProfile.authMode() == null ? "unspecified" : reviewerProfile.authMode();
            Map<String, Object> intent = new LinkedHashMap<>();
            intent.put("schemaVersion", (long) PlanReviewBundle.SCHEMA_VERSION);
            intent.put("runId", runId);
            intent.put("round", (long) round);
            intent.put("slot", "reviewer");
            intent.put("assignmentId", loaded.expectedAssignment().assignmentId());
            intent.put("profile", reviewerProfile.name());
            intent.put("declaredVendor", Profile.canonicalVendor(reviewerProfile.independenceVendor()));
            if (reviewerProfile.model() != null) intent.put("declaredModel", reviewerProfile.model());
            intent.put("authMode", authModeLabel);
            intent.put("scrubbedEnvKeys", List.copyOf(scrubbed));
            intent.put("accessMode", allowRepoRead ? "allow-repo-read" : "isolated-plan");
            intent.put("startedAt", timestamp.toString());
            intent.put("commandPreview", built == null ? List.of("api") : built.sanitizedCommand());
            try {
                JsonFile.writeOnceBytesAtomically(intentPath, PlanReviewBundle.canonicalJsonBytes(intent));
            } catch (FileAlreadyExistsException race) {
                PlanReviewEvaluator.Evaluation holdEval = PlanReviewEvaluator.evaluate(
                        new PlanReviewEvaluator.Input(true, true, List.of(), diagnostics.size(),
                                round, maxRounds, r2EnabledAndFunded));
                PlanReviewStore.BriefPaths briefs = PlanReviewStore.writeBriefs(
                        roundDir, runId, round, loaded.contextManifest(), loaded.assignment(),
                        loaded.origin(), holdEval, List.of(), diagnostics);
                deleteEphemeralWorkDir(workDir);
                return new PreparedDispatch(false,
                        buildOutcome(false, "dispatch_intent_unsettled",
                                "concurrent dispatch detected; holding without retry",
                                runId, round, holdEval, List.of(), briefs, null),
                        null, null, null, null, null, Set.of());
            }

            return new PreparedDispatch(true, null, built, workDir,
                    dispatchDir.resolve("reviewer-stdout.raw"),
                    dispatchDir.resolve("reviewer-stderr.raw"),
                    authModeLabel, scrubbed);
        });

        if (!prepared.shouldLaunch()) {
            return prepared.immediateResult();
        }

        // One launch outside the lock: a direct CLI process, or one API completion.
        ProcessRunner.Result processResult = null;
        String launchError = null;
        if (prepared.command() == null) {
            try {
                String prompt = Files.readString(roundDir.resolve("prompt.md"));
                dev.oseer.execution.ApiExecutor.PlanAnswer answer =
                        new dev.oseer.execution.ApiExecutor().completePlanReview(
                                runId, reviewerProfile, prompt);
                if (!answer.ok()) {
                    launchError = answer.error();
                } else {
                    String wrapped = answer.model() == null || answer.model().isBlank()
                            ? answer.text()
                            : Json.write(Map.of(
                                    "model_reported", answer.model(),
                                    "response", answer.text()));
                    Files.writeString(prepared.stdoutFile(), wrapped);
                    processResult = new ProcessRunner.Result(
                            List.of("api"), 0, false, 0, wrapped, "", false, false);
                }
            } catch (Exception failed) {
                launchError = "api execution error: " + failed.getMessage();
            }
        } else {
        ProcessRunner runner = prepared.scrubbedVars().isEmpty()
                ? baseProcesses
                : baseProcesses.withoutEnvironmentAndOverrides(prepared.scrubbedVars());
        dev.oseer.git.GitRepository checkout = null;
        dev.oseer.git.GitRepository.WorkingTreeSnapshot before = null;
        try {
            if (declaresContainedFlag(reviewerProfile)) {
                checkout = new dev.oseer.git.GitRepository(projectRoot, baseProcesses);
                try {
                    before = checkout.snapshotWorkingTree();
                } catch (IOException noFingerprint) {
                    throw new IllegalStateException("checkout_unfingerprintable: '"
                            + CONTAINED_PERMISSION_FLAG + "' is contained by a checkout fingerprint, "
                            + "and this checkout cannot be fingerprinted (" + noFingerprint.getMessage()
                            + "); not launched");
                }
            }
            processResult = runner.run(
                    prepared.command().command(),
                    prepared.workDir(),
                    Duration.ofMinutes(reviewerProfile.wallClockMinutes()),
                    ProcessRunner.DEFAULT_CAPTURE_BYTES,
                    prepared.command().stdinText(),
                    prepared.stdoutFile(),
                    prepared.stderrFile(),
                    reviewerProfile.stallTimeout(Profile.streamsProgress(prepared.command().command())));
        } catch (IllegalStateException refused) {
            launchError = refused.getMessage();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            launchError = "process interrupted: " + interrupted.getMessage();
        } catch (Exception failed) {
            launchError = "process execution error: " + failed.getMessage();
        } finally {
            // The fingerprint is compared however the call ended: a reviewer that wrote and
            // then failed, timed out or was interrupted moved the tree just the same.
            // Snapshots cover what Git sees; an ignored path or one outside the checkout is
            // not, which is why the call also runs in its own temporary directory.
            if (before != null) {
                String violation = restoreIfMoved(checkout, before);
                if (violation != null) {
                    processResult = null;
                    launchError = violation;
                }
            }
            deleteEphemeralWorkDir(prepared.workDir());
        }
        }

        // Settle under the lock. A receipt that appeared while the process ran is quarantined.
        ProcessRunner.Result finalResult = processResult;
        String finalLaunchError = launchError;
        return JsonFile.underExclusiveLock(lockAnchor, PlanReviewBundle.LOCK_NAME, () -> {
            PlanReviewStore.LoadedExport loaded = PlanReviewStore.loadVerifiedExport(roundDir, runId);
            if (!loaded.ok()) {
                return PlanReviewStore.fail(loaded.errorCode(), loaded.errorMessage(), runId);
            }
            List<Map<String, Object>> diagnostics = PlanReviewStore.loadDiagnostics(roundDir);
            Instant settledAt = Instant.now();

            if (finalLaunchError != null || finalResult == null || !finalResult.ok()) {
                String failureReason = finalLaunchError != null ? finalLaunchError
                        : finalResult == null ? "no process result"
                        : finalResult.timedOut() ? "process timed out"
                        : finalResult.stalled() ? "process stalled"
                        : finalResult.outputLimitExceeded() ? "output limit exceeded"
                        : "non-zero exit code: " + finalResult.exitCode();
                Map<String, Object> diag = new LinkedHashMap<>();
                diag.put("importedAt", settledAt.toString());
                diag.put("layer", "dispatch");
                diag.put("slot", "reviewer");
                diag.put("profile", reviewerProfile.name());
                diag.put("errors", List.of(failureReason));
                if (finalResult != null) {
                    diag.put("exitCode", (long) finalResult.exitCode());
                    diag.put("timedOut", finalResult.timedOut());
                    diag.put("stalled", finalResult.stalled());
                    if (finalResult.stderr() != null && !finalResult.stderr().isBlank()) {
                        diag.put("stderrPreview", truncate(finalResult.stderr(), 1000));
                    }
                }
                PlanReviewStore.saveDiagnostic(roundDir, diagnostics.size() + 1, diag);
                diagnostics = PlanReviewStore.loadDiagnostics(roundDir);
                PlanReviewEvaluator.Evaluation holdEval = PlanReviewEvaluator.evaluate(
                        new PlanReviewEvaluator.Input(true, true, List.of(), diagnostics.size(),
                                round, maxRounds, r2EnabledAndFunded));
                PlanReviewStore.BriefPaths briefs = PlanReviewStore.writeBriefs(
                        roundDir, runId, round, loaded.contextManifest(), loaded.assignment(),
                        loaded.origin(), holdEval, List.of(), diagnostics);
                return buildOutcome(false, "cli_dispatch_hold", failureReason,
                        runId, round, holdEval, List.of(), briefs, null);
            }

            Path planted = roundDir.resolve("receipt.json");
            if (Files.isRegularFile(planted)) {
                PlanReviewStore.quarantineFile(roundDir, planted);
                return recordHoldDiagnostic(roundDir, runId, round, maxRounds, r2EnabledAndFunded, loaded,
                        diagnostics, settledAt, "dispatch", "planted_receipt",
                        List.of("receipt.json appeared before the controller published it"),
                        new byte[0], reviewerProfile.name());
            }

            byte[] rawStdout = Files.isRegularFile(prepared.stdoutFile())
                    ? Files.readAllBytes(prepared.stdoutFile()) : new byte[0];
            ExtractedPayload extracted = extractOutput(rawStdout, reviewerProfile, prepared.command());
            if (!extracted.ok()) {
                return recordHoldDiagnostic(roundDir, runId, round, maxRounds, r2EnabledAndFunded, loaded,
                        diagnostics, settledAt, "decode", "cli_response_invalid_decode",
                        List.of(extracted.error()), rawStdout, reviewerProfile.name());
            }

            ReviewResponseValidator.Result validation = ReviewResponseValidator.validateRawBytes(
                    extracted.payloadBytes(), loaded.savedSchema(), loaded.expectedAssignment());
            if (!validation.valid()) {
                return recordHoldDiagnostic(roundDir, runId, round, maxRounds, r2EnabledAndFunded, loaded,
                        diagnostics, settledAt, validation.layer(), "cli_response_invalid_" + validation.layer(),
                        validation.errors(), rawStdout, reviewerProfile.name());
            }

            String reportedModel = extracted.modelReported();
            String requestedModel = prepared.command() == null
                    ? reviewerProfile.model() : launchModel(prepared.command().command());
            Provenance provenance = evaluateProvenance(reviewerProfile, reportedModel, extracted.sessionModel(), authorVendor);
            if (strictProvenance && !"independent".equals(provenance.assurance())) {
                return recordHoldDiagnostic(roundDir, runId, round, maxRounds, r2EnabledAndFunded, loaded,
                        diagnostics, settledAt, "provenance", "strict_provenance_unproven",
                        List.of(provenance.detail()), rawStdout, reviewerProfile.name());
            }

            Map<String, Object> parsed = validation.parsed();
            String canonicalSha = PlanReviewBundle.canonicalPayloadSha256(parsed);
            String rawSha = PlanReviewBundle.sha256Hex(rawStdout);
            String publishNonce = PlanReviewBundle.newPublishNonce();

            Map<String, Object> receipt = new LinkedHashMap<>();
            receipt.put("schemaVersion", (long) PlanReviewBundle.SCHEMA_VERSION);
            receipt.put("publisher", PlanReviewBundle.PUBLISHER);
            receipt.put("publishNonce", publishNonce);
            receipt.put("runId", runId);
            receipt.put("round", (long) round);
            receipt.put("transport", "api".equals(reviewerProfile.runner()) ? "api_auto" : "cli_auto");
            receipt.put("profile", reviewerProfile.name());
            receipt.put("profileFingerprint", reviewProfileFingerprint(reviewerProfile));
            if (authorVendor != null) receipt.put("authorVendor", authorVendor);
            receipt.put("declaredVendor", Profile.canonicalVendor(reviewerProfile.independenceVendor()));
            if (reviewerProfile.model() != null) receipt.put("declaredModel", reviewerProfile.model());
            copyModelEvidence(receipt, requestedModel, extracted);
            receipt.put("authMode", prepared.authModeLabel());
            receipt.put("accessMode", allowRepoRead ? "allow-repo-read" : "isolated-plan");
            receipt.put("assurance", provenance.assurance());
            receipt.put("provenanceStatus", provenance.status());
            receipt.put("importedAt", settledAt.toString());
            receipt.put("canonicalPayloadSha256", canonicalSha);
            receipt.put("rawBytesSha256", rawSha);
            receipt.put("payload", parsed);

            PlanReviewStore.recordPublication(roundDir, receipt);
            JsonFile.writeOnceBytesAtomically(roundDir.resolve("receipt.json"),
                    PlanReviewBundle.canonicalJsonBytes(receipt));

            List<Map<String, Object>> currentReceipts = PlanReviewStore.loadAcceptedReceipts(roundDir);
            PlanReviewEvaluator.Evaluation evaluation = PlanReviewEvaluator.evaluate(
                    new PlanReviewEvaluator.Input(true, false, currentReceipts, diagnostics.size(),
                            round, maxRounds, r2EnabledAndFunded));
            PlanReviewStore.BriefPaths briefs = PlanReviewStore.writeBriefs(
                    roundDir, runId, round, loaded.contextManifest(), loaded.assignment(),
                    loaded.origin(), evaluation, currentReceipts, diagnostics);

            Map<String, Object> extra = modelReport(currentReceipts, roundDir, round);
            extra.put("auth_mode", prepared.authModeLabel());
            extra.put("access_mode", allowRepoRead ? "allow-repo-read" : "isolated-plan");
            return buildOutcome(true, "reviewed", null, runId, round, evaluation, currentReceipts, briefs, extra);
        });
    }

    @SuppressWarnings("unchecked")
    private static PlanReviewStore.OperationResult executeRound2Reconciliation(
            Path projectRoot, Path planReviewDir, Path lockAnchor, String runId, int maxRounds,
            Profile authorProfile, Path authorLauncher, Profile reviewerProfile, Path reviewerLauncher, String authorVendor,
            boolean allowRepoRead, boolean strictProvenance, Set<String> extraScrubbedEnvVars,
            ProcessRunner baseProcesses, Instant timestamp) throws Exception {
        Path round1Dir = planReviewDir.resolve("round-1");
        Path round2Dir = planReviewDir.resolve("round-2");

        // Enforce R1 reviewer pinning before spending launch #2 (author).
        List<Map<String, Object>> r1Receipts = PlanReviewStore.loadAcceptedReceipts(round1Dir);
        Map<String, Object> pinned = r1Receipts.size() == 1 ? r1Receipts.getFirst() : Map.of();
        if (!reviewerProfile.name().equals(pinned.get("profile"))
                || !reviewProfileFingerprint(reviewerProfile).equals(pinned.get("profileFingerprint"))
                || !Objects.equals(authorVendor, pinned.get("authorVendor"))) {
            return PlanReviewStore.fail("r2_reviewer_mismatch",
                    "Round-2 requires the same reviewer configuration and initial author vendor recorded in Round-1",
                    runId);
        }

        // Step 5a: Prepare + single-flight R2 Author dispatch (launch #2).
        PreparedDispatch authorPrepared = JsonFile.underExclusiveLock(lockAnchor, PlanReviewBundle.LOCK_NAME, () -> {
            if (Files.isRegularFile(round2Dir.resolve(PlanReviewBundle.READY_FILE))) {
                return new PreparedDispatch(false, null, null, null, null, null, null, Set.of());
            }
            Path authorIntentPath = round2Dir.resolve(PlanReviewBundle.AUTHOR_INTENT_FILE);
            Path authorReceiptPath = round2Dir.resolve(PlanReviewBundle.AUTHOR_RECEIPT_FILE);
            if (Files.isRegularFile(authorIntentPath) && !Files.isRegularFile(authorReceiptPath)) {
                return new PreparedDispatch(false,
                        buildHoldOnly(runId, 2, "dispatch_intent_unsettled",
                                "Round-2 author intent is unsettled; holding without retry"),
                        null, null, null, null, null, Set.of());
            }

            PlanReviewStore.LoadedExport r1Loaded = PlanReviewStore.loadVerifiedExport(round1Dir, runId);
            if (!r1Loaded.ok()) {
                return new PreparedDispatch(false,
                        PlanReviewStore.fail(r1Loaded.errorCode(), r1Loaded.errorMessage(), runId),
                        null, null, null, null, null, Set.of());
            }
            if (Files.isRegularFile(authorReceiptPath)) {
                Map<String, Object> assignment = Json.parseObjectStrictUtf8(
                        Files.readAllBytes(round2Dir.resolve(PlanReviewBundle.AUTHOR_ASSIGNMENT_FILE)));
                byte[] response = Files.readAllBytes(authorReceiptPath);
                byte[] basePlan = Files.readAllBytes(round1Dir.resolve("input").resolve("plan.md"));
                AuthorResponseValidator.Result validated = AuthorResponseValidator.validateRawBytes(
                        response, expectedAuthorAssignment(assignment), basePlan);
                if (!validated.valid()) {
                    return new PreparedDispatch(false,
                            buildHoldOnly(runId, 2, "author_response_invalid",
                                    "stored Round-2 author response failed validation: " + validated.errors()),
                            null, null, null, null, null, Set.of());
                }
                publishRound2Export(round1Dir, round2Dir, lockAnchor, runId, maxRounds, basePlan, validated.parsed(),
                        PlanReviewBundle.sha256Hex(response), timestamp);
                return new PreparedDispatch(false, null, null, null, null, null, null, Set.of());
            }
            Map<String, Object> r1Receipt = Json.parseObjectStrictUtf8(
                    Files.readAllBytes(round1Dir.resolve("receipt.json")));
            Map<String, Object> r1Payload = (Map<String, Object>) r1Receipt.get("payload");
            byte[] r1PlanBytes = Files.readAllBytes(round1Dir.resolve("input").resolve("plan.md"));
            String r1PlanText = PlanReviewBundle.decodeStrictUtf8(r1PlanBytes, "round-1 plan");
            String r1RevHash = r1Loaded.expectedAssignment().revisionHash();

            Files.createDirectories(round2Dir);
            String authorAssignmentId = "pr-" + runId + "-r2-author-"
                    + PlanReviewBundle.sha256Hex(Files.readAllBytes(round1Dir.resolve("receipt.json"))).substring(0, 12);
            Map<String, Object> authorAssignment = new LinkedHashMap<>();
            authorAssignment.put("schemaVersion", (long) PlanReviewBundle.SCHEMA_VERSION);
            authorAssignment.put("runId", runId);
            authorAssignment.put("round", 2L);
            authorAssignment.put("assignmentId", authorAssignmentId);
            authorAssignment.put("decisionId", PlanReviewBundle.DECISION_ID);
            authorAssignment.put("baseRevisionHash", r1RevHash);

            Path authorAssignmentPath = round2Dir.resolve(PlanReviewBundle.AUTHOR_ASSIGNMENT_FILE);
            if (!Files.isRegularFile(authorAssignmentPath)) {
                JsonFile.writeOnceBytesAtomically(authorAssignmentPath,
                        PlanReviewBundle.canonicalJsonBytes(authorAssignment));
            }
            String authorPrompt = PlanReviewBundle.renderAuthorReconciliationPrompt(
                    r1PlanText,
                    String.valueOf(r1Loaded.contextManifest().getOrDefault("goal", "")),
                    String.valueOf(r1Loaded.contextManifest().getOrDefault("targetScope", PlanReviewBundle.DEFAULT_TARGET_SCOPE)),
                    authorAssignmentId, r1RevHash, r1Payload);
            Path authorPromptPath = round2Dir.resolve(PlanReviewBundle.AUTHOR_PROMPT_FILE);
            if (!Files.isRegularFile(authorPromptPath)) {
                JsonFile.writeOnceBytesAtomically(authorPromptPath, authorPrompt.getBytes(StandardCharsets.UTF_8));
            }

            Path dispatchDir = round2Dir.resolve("dispatch");
            Files.createDirectories(dispatchDir);
            Path workDir = isolatedWorkDirectory(allowRepoRead, projectRoot);
            Path authorPromptForChild = stageIsolatedInputs(workDir, authorPromptPath, null, allowRepoRead);
            CliCommandBuilder.BuiltCommand built;
            try {
                built = CliCommandBuilder.buildStandalone(new CliCommandBuilder.StandaloneRequest(
                        authorProfile,
                        workDir,
                        authorPromptForChild,
                        null,
                        allowRepoRead ? projectRoot : null,
                        allowRepoRead ? dispatchDir : workDir,
                        runId,
                        PlanReviewBundle.DECISION_ID), authorLauncher, reviewArguments(authorProfile, authorLauncher));
            } catch (Exception failed) {
                deleteEphemeralWorkDir(workDir);
                return new PreparedDispatch(false,
                        PlanReviewStore.fail("cli_command_build_failed", failed.getMessage(), runId),
                        null, null, null, null, null, Set.of());
            }
            if (!built.deliverable()) {
                deleteEphemeralWorkDir(workDir);
                return new PreparedDispatch(false,
                        PlanReviewStore.fail("cli_command_undeliverable",
                                "author CLI command is not deliverable: "
                                        + built.deliverabilityCheck().get("undeliverable_arguments"),
                                runId),
                        null, null, null, null, null, Set.of());
            }

            Set<String> scrubbed = scrubbedEnvFor(authorProfile, extraScrubbedEnvVars);
            String authModeLabel = authorProfile.authMode() == null ? "unspecified" : authorProfile.authMode();
            Map<String, Object> intent = new LinkedHashMap<>();
            intent.put("schemaVersion", (long) PlanReviewBundle.SCHEMA_VERSION);
            intent.put("runId", runId);
            intent.put("round", 2L);
            intent.put("slot", "author");
            intent.put("assignmentId", authorAssignmentId);
            intent.put("profile", authorProfile.name());
            intent.put("declaredVendor", Profile.canonicalVendor(authorProfile.independenceVendor()));
            if (authorProfile.model() != null) intent.put("declaredModel", authorProfile.model());
            intent.put("authMode", authModeLabel);
            intent.put("scrubbedEnvKeys", List.copyOf(scrubbed));
            intent.put("accessMode", allowRepoRead ? "allow-repo-read" : "isolated-plan");
            intent.put("startedAt", timestamp.toString());
            intent.put("commandPreview", built.sanitizedCommand());
            try {
                JsonFile.writeOnceBytesAtomically(authorIntentPath, PlanReviewBundle.canonicalJsonBytes(intent));
            } catch (FileAlreadyExistsException race) {
                deleteEphemeralWorkDir(workDir);
                return new PreparedDispatch(false,
                        buildHoldOnly(runId, 2, "dispatch_intent_unsettled",
                                "concurrent Round-2 author dispatch; holding without retry"),
                        null, null, null, null, null, Set.of());
            }

            return new PreparedDispatch(true, null, built, workDir,
                    dispatchDir.resolve("author-stdout.raw"),
                    dispatchDir.resolve("author-stderr.raw"),
                    authModeLabel, scrubbed);
        });

        if (!authorPrepared.shouldLaunch() && authorPrepared.immediateResult() != null) {
            return authorPrepared.immediateResult();
        }

        if (authorPrepared.shouldLaunch()) {
            ProcessRunner runner = authorPrepared.scrubbedVars().isEmpty()
                    ? baseProcesses
                    : baseProcesses.withoutEnvironmentAndOverrides(authorPrepared.scrubbedVars());
            ProcessRunner.Result authorProcess = null;
            String authorError = null;
            try {
                authorProcess = runner.run(
                        authorPrepared.command().command(),
                        authorPrepared.workDir(),
                        Duration.ofMinutes(authorProfile.wallClockMinutes()),
                        ProcessRunner.DEFAULT_CAPTURE_BYTES,
                        authorPrepared.command().stdinText(),
                        authorPrepared.stdoutFile(),
                        authorPrepared.stderrFile(),
                        authorProfile.stallTimeout(Profile.streamsProgress(authorPrepared.command().command())));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                authorError = "author process interrupted: " + interrupted.getMessage();
            } catch (Exception failed) {
                authorError = "author process error: " + failed.getMessage();
            } finally {
                deleteEphemeralWorkDir(authorPrepared.workDir());
            }

            ProcessRunner.Result finalAuthorRes = authorProcess;
            String finalAuthorErr = authorError;
            PlanReviewStore.OperationResult authorSettled = JsonFile.underExclusiveLock(
                    lockAnchor, PlanReviewBundle.LOCK_NAME, () -> {
                List<Map<String, Object>> diagnostics = PlanReviewStore.loadDiagnostics(round2Dir);
                Instant settledAt = Instant.now();
                if (finalAuthorErr != null || finalAuthorRes == null || !finalAuthorRes.ok()) {
                    String reason = finalAuthorErr != null ? finalAuthorErr
                            : finalAuthorRes == null ? "no author process result"
                            : finalAuthorRes.timedOut() ? "author process timed out"
                            : finalAuthorRes.stalled() ? "author process stalled"
                            : "author non-zero exit code: " + finalAuthorRes.exitCode();
                    Map<String, Object> diag = new LinkedHashMap<>();
                    diag.put("importedAt", settledAt.toString());
                    diag.put("layer", "dispatch");
                    diag.put("slot", "author");
                    diag.put("profile", authorProfile.name());
                    diag.put("errors", List.of(reason));
                    PlanReviewStore.saveDiagnostic(round2Dir, diagnostics.size() + 1, diag);
                    return buildHoldOnly(runId, 2, "cli_dispatch_hold", reason);
                }

                byte[] rawStdout = Files.isRegularFile(authorPrepared.stdoutFile())
                        ? Files.readAllBytes(authorPrepared.stdoutFile()) : new byte[0];
                ExtractedPayload extracted = extractOutput(rawStdout, authorProfile, authorPrepared.command());
                if (!extracted.ok()) {
                    Map<String, Object> diag = new LinkedHashMap<>();
                    diag.put("importedAt", settledAt.toString());
                    diag.put("layer", "decode");
                    diag.put("slot", "author");
                    diag.put("errors", List.of(extracted.error()));
                    PlanReviewStore.saveDiagnostic(round2Dir, diagnostics.size() + 1, diag);
                    return buildHoldOnly(runId, 2, "cli_response_invalid_decode", extracted.error());
                }

                Provenance authorEvidence = modelProvenance(authorProfile, extracted.modelReported(), extracted.sessionModel());
                if (strictProvenance && authorEvidence != null) {
                    String reason = authorEvidence.detail();
                    PlanReviewStore.saveDiagnostic(round2Dir, diagnostics.size() + 1, Map.of(
                            "importedAt", settledAt.toString(), "layer", "provenance",
                            "slot", "author", "profile", authorProfile.name(), "errors", List.of(reason)));
                    return buildHoldOnly(runId, 2, "strict_provenance_unproven", reason);
                }

                Map<String, Object> authorAssignment = Json.parseObjectStrictUtf8(
                        Files.readAllBytes(round2Dir.resolve(PlanReviewBundle.AUTHOR_ASSIGNMENT_FILE)));
                byte[] r1PlanBytes = Files.readAllBytes(round1Dir.resolve("input").resolve("plan.md"));
                AuthorResponseValidator.ExpectedAuthorAssignment expected = expectedAuthorAssignment(authorAssignment);
                AuthorResponseValidator.Result validation = AuthorResponseValidator.validateRawBytes(
                        extracted.payloadBytes(), expected, r1PlanBytes);
                if (!validation.valid()) {
                    Map<String, Object> diag = new LinkedHashMap<>();
                    diag.put("importedAt", settledAt.toString());
                    diag.put("layer", validation.layer());
                    diag.put("slot", "author");
                    diag.put("errors", validation.errors());
                    PlanReviewStore.saveDiagnostic(round2Dir, diagnostics.size() + 1, diag);
                    return buildHoldOnly(runId, 2, "cli_response_invalid_" + validation.layer(),
                            "author response failed " + validation.layer() + " validation: " + validation.errors());
                }

                Map<String, Object> authorModel = new LinkedHashMap<>();
                copyModelEvidence(authorModel, launchModel(authorPrepared.command().command()), extracted);
                authorModel.put("provenanceStatus", authorEvidence == null
                        ? "completion_model_reported" : authorEvidence.status());
                JsonFile.writeBytesAtomically(round2Dir.resolve(PlanReviewBundle.AUTHOR_MODEL_FILE),
                        PlanReviewBundle.canonicalJsonBytes(authorModel));

                Map<String, Object> authorPayload = validation.parsed();
                byte[] authorResponseBytes = PlanReviewBundle.canonicalJsonBytes(authorPayload);
                String authorResponseSha = PlanReviewBundle.sha256Hex(authorResponseBytes);
                JsonFile.writeOnceBytesAtomically(round2Dir.resolve(PlanReviewBundle.AUTHOR_RECEIPT_FILE),
                        authorResponseBytes);

                // Controller builds Round-2 immutable snapshot, diff (if REVISE), and export-ready.json.
                publishRound2Export(round1Dir, round2Dir, lockAnchor, runId, maxRounds,
                        r1PlanBytes, authorPayload, authorResponseSha, settledAt);
                return null;
            });

            if (authorSettled != null) return authorSettled;
        }

        // Step 5b: Execute Round 2 Reviewer (launch #3, pinned to R1 reviewer, terminal).
        return executeReviewerRound(
                projectRoot, planReviewDir, lockAnchor, runId, 2, maxRounds, false,
                reviewerProfile, reviewerLauncher, authorVendor, allowRepoRead, strictProvenance,
                extraScrubbedEnvVars, baseProcesses, timestamp);
    }

    @SuppressWarnings("unchecked")
    private static void publishRound2Export(
            Path round1Dir, Path round2Dir, Path lockAnchor, String runId, int maxRounds,
            byte[] r1PlanBytes, Map<String, Object> authorPayload, String authorResponseSha,
            Instant timestamp) throws IOException {
        Map<String, Object> r1Context = Json.parseObjectStrictUtf8(
                Files.readAllBytes(round1Dir.resolve("context-manifest.json")));
        Map<String, Object> r1Receipt = Json.parseObjectStrictUtf8(
                Files.readAllBytes(round1Dir.resolve("receipt.json")));
        Map<String, Object> r1Payload = (Map<String, Object>) r1Receipt.get("payload");
        byte[] r1SchemaBytes = Files.readAllBytes(round1Dir.resolve("schema.json"));
        byte[] r1OriginBytes = Files.isRegularFile(round1Dir.resolve("origin.json"))
                ? Files.readAllBytes(round1Dir.resolve("origin.json"))
                : PlanReviewBundle.canonicalJsonBytes(Map.of("schemaVersion", (long) PlanReviewBundle.SCHEMA_VERSION));

        String action = String.valueOf(authorPayload.get("action"));
        String r1PlanText = PlanReviewBundle.decodeStrictUtf8(r1PlanBytes, "round-1 plan");
        byte[] r2PlanBytes;
        String r2PlanText;
        String diffText = null;
        String diffSha = null;

        if ("REVISE".equals(action)) {
            r2PlanText = String.valueOf(authorPayload.get("revisedPlanMarkdown"));
            r2PlanBytes = r2PlanText.getBytes(StandardCharsets.UTF_8);
            diffText = PlanReviewBundle.unifiedLineDiff(r1PlanText, r2PlanText, "round-1/plan.md", "round-2/plan.md");
            byte[] diffBytes = diffText.getBytes(StandardCharsets.UTF_8);
            diffSha = PlanReviewBundle.sha256Hex(diffBytes);
            publishExportFile(round2Dir.resolve(PlanReviewBundle.PLAN_DIFF_FILE), diffBytes);
        } else {
            // REBUT: plan bytes and revisionHash remain identical to Round 1.
            r2PlanBytes = r1PlanBytes;
            r2PlanText = r1PlanText;
        }

        String r2RevisionHash = PlanReviewBundle.sha256Hex(r2PlanBytes);
        String schemaHash = PlanReviewBundle.sha256Hex(r1SchemaBytes);
        String targetScope = String.valueOf(r1Context.getOrDefault("targetScope", PlanReviewBundle.DEFAULT_TARGET_SCOPE));
        String goal = String.valueOf(r1Context.getOrDefault("goal", ""));
        String planFilename = String.valueOf(r1Context.getOrDefault("planFilename", "plan.md"));
        List<String> inventory = new ArrayList<>();
        if (r1Context.get("evidenceInventory") instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof String s) inventory.add(s);
            }
        }
        if (inventory.isEmpty()) inventory.add(PlanReviewBundle.DEFAULT_EVIDENCE_REF);

        Map<String, Object> rubric = PlanReviewBundle.buildRubric(
                PlanReviewBundle.DECISION_ID, r2RevisionHash, targetScope, maxRounds);
        byte[] rubricBytes = PlanReviewBundle.canonicalJsonBytes(rubric);
        String rubricHash = PlanReviewBundle.sha256Hex(rubricBytes);

        String priorReceiptSha = PlanReviewBundle.sha256Hex(Files.readAllBytes(round1Dir.resolve("receipt.json")));
        Map<String, Object> contextManifest = PlanReviewBundle.buildR2ContextManifest(
                runId, PlanReviewBundle.DECISION_ID, targetScope, goal, planFilename,
                r2RevisionHash, rubricHash, schemaHash, inventory,
                priorReceiptSha, authorResponseSha, action, diffSha);
        byte[] contextBytes = PlanReviewBundle.canonicalJsonBytes(contextManifest);
        String contextHash = PlanReviewBundle.sha256Hex(contextBytes);

        String assignmentId = PlanReviewBundle.opaqueAssignmentId(runId, 2, contextHash);
        Map<String, Object> assignment = PlanReviewBundle.buildAssignment(
                runId, 2, assignmentId, PlanReviewBundle.DECISION_ID,
                r2RevisionHash, rubricHash, contextHash, targetScope, "cli_auto", inventory);
        byte[] assignmentBytes = PlanReviewBundle.canonicalJsonBytes(assignment);
        String assignmentHash = PlanReviewBundle.sha256Hex(assignmentBytes);

        String r2Prompt = PlanReviewBundle.renderR2ReviewerPrompt(
                r2PlanText, goal, targetScope, assignment, inventory, r1Payload, authorPayload, diffText);
        byte[] r2PromptBytes = r2Prompt.getBytes(StandardCharsets.UTF_8);
        String r2PromptHash = PlanReviewBundle.sha256Hex(r2PromptBytes);

        publishExportFile(round2Dir.resolve("input").resolve("plan.md"), r2PlanBytes);
        publishExportFile(round2Dir.resolve("rubric.json"), rubricBytes);
        publishExportFile(round2Dir.resolve("schema.json"), r1SchemaBytes);
        publishExportFile(round2Dir.resolve("context-manifest.json"), contextBytes);
        publishExportFile(round2Dir.resolve("assignment.json"), assignmentBytes);
        publishExportFile(round2Dir.resolve("origin.json"), r1OriginBytes);
        publishExportFile(round2Dir.resolve("prompt.md"), r2PromptBytes);

        Map<String, Object> ready = new LinkedHashMap<>();
        ready.put("schemaVersion", (long) PlanReviewBundle.SCHEMA_VERSION);
        ready.put("protocolVersion", (long) PlanReviewBundle.PROTOCOL_VERSION);
        ready.put("runId", runId);
        ready.put("round", 2L);
        ready.put("exportedAt", timestamp.toString());
        Map<String, Object> files = new LinkedHashMap<>();
        files.put("input/plan.md", r2RevisionHash);
        files.put("rubric.json", rubricHash);
        files.put("schema.json", schemaHash);
        files.put("context-manifest.json", contextHash);
        files.put("assignment.json", assignmentHash);
        files.put("origin.json", PlanReviewBundle.sha256Hex(r1OriginBytes));
        files.put("prompt.md", r2PromptHash);
        files.put(PlanReviewBundle.AUTHOR_RECEIPT_FILE, authorResponseSha);
        Path authorModel = round2Dir.resolve(PlanReviewBundle.AUTHOR_MODEL_FILE);
        if (Files.isRegularFile(authorModel)) {
            files.put(PlanReviewBundle.AUTHOR_MODEL_FILE, PlanReviewBundle.sha256Hex(Files.readAllBytes(authorModel)));
        }
        if (diffSha != null) files.put(PlanReviewBundle.PLAN_DIFF_FILE, diffSha);
        ready.put("files", files);
        JsonFile.writeOnceBytesAtomically(round2Dir.resolve(PlanReviewBundle.READY_FILE),
                PlanReviewBundle.canonicalJsonBytes(ready));

        if (Files.isRegularFile(lockAnchor)) {
            Map<String, Object> manifest = new LinkedHashMap<>(
                    Json.parseObjectStrictUtf8(Files.readAllBytes(lockAnchor)));
            manifest.put("currentRound", 2L);
            JsonFile.writeBytesAtomically(lockAnchor, PlanReviewBundle.canonicalJsonBytes(manifest));
        }
    }

    private static AuthorResponseValidator.ExpectedAuthorAssignment expectedAuthorAssignment(
            Map<String, Object> assignment) {
        return new AuthorResponseValidator.ExpectedAuthorAssignment(
                String.valueOf(assignment.get("assignmentId")),
                String.valueOf(assignment.get("decisionId")),
                String.valueOf(assignment.get("baseRevisionHash")));
    }

    private static void publishExportFile(Path path, byte[] bytes) throws IOException {
        if (Files.isRegularFile(path)) {
            if (!java.util.Arrays.equals(Files.readAllBytes(path), bytes)) {
                throw new IOException("partial Round-2 export differs from its saved response: " + path.getFileName());
            }
            return;
        }
        JsonFile.writeOnceBytesAtomically(path, bytes);
    }

    private record ExtractedPayload(boolean ok, byte[] payloadBytes, String modelReported,
                                    String sessionModel, String error) {
        private ExtractedPayload(boolean ok, byte[] payloadBytes, String modelReported, String error) {
            this(ok, payloadBytes, modelReported, null, error);
        }
    }

    private static boolean runsAgy(Profile profile, Path launcher) {
        if (!"google".equals(Profile.canonicalVendor(profile.independenceVendor()))) return false;
        String executable = launcher == null ? profile.command() : launcher.toString();
        if (executable == null) return false;
        String name = executable.replace('\\', '/');
        return name.substring(name.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT).matches("agy(?:[.](?:exe|cmd|bat))?");
    }

    private static List<String> reviewArguments(Profile profile, Path launcher) {
        if (!runsAgy(profile, launcher)) return profile.args();
        List<String> args = new ArrayList<>(profile.args());
        for (int i = 0; i < args.size(); i++) {
            if ("--output-format".equals(args.get(i)) && i + 1 < args.size() && "json".equals(args.get(i + 1))) {
                args.set(i + 1, "stream-json");
            } else if ("--output-format=json".equals(args.get(i))) {
                args.set(i, "--output-format=stream-json");
            }
        }
        return args;
    }

    private static ExtractedPayload extractOutput(byte[] output, Profile profile, CliCommandBuilder.BuiltCommand command) {
        if (command != null && "google".equals(Profile.canonicalVendor(profile.independenceVendor()))) {
            List<String> args = command.command();
            for (int i = 1; i < args.size(); i++) {
                if ("--output-format=stream-json".equals(args.get(i))
                        || ("--output-format".equals(args.get(i)) && i + 1 < args.size()
                            && "stream-json".equals(args.get(i + 1)))) {
                    return extractAgyStream(output);
                }
            }
        }
        return extractStrictPayload(output);
    }

    private static ExtractedPayload extractAgyStream(byte[] output) {
        try {
            String text = PlanReviewBundle.decodeStrictUtf8(output, "agy stdout");
            String conversation = null;
            String sessionModel = null;
            ExtractedPayload result = null;
            for (String line : text.split("\\r?\\n")) {
                if (line.isBlank()) continue;
                Map<String, Object> frame = Json.parseObjectStrict(line);
                if (result != null) return invalidAgy("extra output after result");
                Object event = frame.get("event");
                if (conversation == null) {
                    if (!"init".equals(event) || !(frame.get("conversation_id") instanceof String id)
                            || id.isBlank() || !(frame.get("init") instanceof Map<?, ?> session)) {
                        return invalidAgy("expected init with a conversation ID");
                    }
                    conversation = id;
                    if (session.get("model") instanceof String model && model.matches("[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}")) {
                        sessionModel = model;
                    }
                } else if ("result".equals(event)) {
                    if (!(frame.get("result") instanceof Map<?, ?> terminal)
                            || !conversation.equals(terminal.get("conversation_id"))) {
                        return invalidAgy("result has a different conversation ID");
                    }
                    if (!"SUCCESS".equals(terminal.get("status"))) return invalidAgy("result did not report SUCCESS");
                    if (!(terminal.get("response") instanceof String body) || body.isBlank()) {
                        return invalidAgy("missing result response");
                    }
                    String reported = terminal.get("model_reported") instanceof String model && !model.isBlank()
                            ? model.strip() : null;
                    result = new ExtractedPayload(true, body.getBytes(StandardCharsets.UTF_8), reported, sessionModel, null);
                } else if (!(event instanceof String) || "init".equals(event)) {
                    return invalidAgy("unexpected event");
                }
            }
            return result == null ? invalidAgy("missing terminal result") : result;
        } catch (IllegalArgumentException | Json.JsonException invalid) {
            return invalidAgy("invalid UTF-8 or JSON event");
        }
    }

    private static ExtractedPayload invalidAgy(String reason) {
        return new ExtractedPayload(false, null, null, "agy stream: " + reason);
    }

    private static void copyModelEvidence(Map<String, Object> evidence, String requested, ExtractedPayload extracted) {
        if (requested != null) evidence.put("requestedModel", requested);
        if (extracted.modelReported() != null) evidence.put("modelReported", extracted.modelReported());
        if (extracted.sessionModel() != null) {
            evidence.put("sessionModel", extracted.sessionModel());
            evidence.put("sessionModelSource", "agy_init");
        }
    }

    static ExtractedPayload extractStrictPayload(byte[] rawStdout) {
        if (rawStdout == null || rawStdout.length == 0) {
            return new ExtractedPayload(false, null, null, "CLI produced empty stdout");
        }
        try {
            Map<String, Object> outer = Json.parseObjectStrictUtf8(rawStdout);
            return payloadFromEnvelope(outer, rawStdout, explicitModelReported(outer));
        } catch (Json.JsonException notOneDocument) {
            return payloadFromJsonl(rawStdout, notOneDocument.getMessage());
        }
    }

    private static ExtractedPayload payloadFromJsonl(byte[] rawStdout, String singleDocumentError) {
        String text = new String(rawStdout, StandardCharsets.UTF_8);
        String modelReported = null;
        byte[] payload = null;
        String payloadError = null;
        boolean sawObject = false;
        for (String line : text.split("\\R")) {
            String trimmed = line.strip();
            if (!trimmed.startsWith("{")) continue;
            Map<String, Object> event;
            try {
                event = Json.parseObjectStrict(trimmed);
            } catch (Json.JsonException ignored) {
                continue;
            }
            sawObject = true;
            String reported = explicitModelReported(event);
            if (reported != null) modelReported = reported;
            Map<String, Object> agent = agentMessage(event);
            if (agent != null) {
                Object body = ((Map<?, ?>) event.get("item")).get("text");
                if (body instanceof String raw) payload = raw.getBytes(StandardCharsets.UTF_8);
                continue;
            }
            ExtractedPayload nested = payloadFromEnvelope(event, trimmed.getBytes(StandardCharsets.UTF_8), modelReported);
            if (nested.ok() && nested.payloadBytes() != null && !isEventOnly(event)) {
                payload = nested.payloadBytes();
                payloadError = null;
            } else if (!nested.ok() && nested.error() != null && eventHasEnvelope(event)) {
                payloadError = nested.error();
            }
        }
        if (payload != null) return new ExtractedPayload(true, payload, modelReported, null);
        if (!sawObject) {
            return new ExtractedPayload(false, null, null,
                    "stdout is not a single strict JSON object: " + singleDocumentError);
        }
        return new ExtractedPayload(false, null, modelReported,
                payloadError == null ? "JSONL stdout has no review payload" : payloadError);
    }

    private static Map<String, Object> modelReport(List<Map<String, Object>> receipts, Path roundDir, int round)
            throws IOException {
        Map<String, Object> model = new LinkedHashMap<>();
        if (receipts.size() == 1) PlanReviewStore.copyModelReport(model, receipts.getFirst());
        if (round == 2) PlanReviewStore.copyAuthorModelReport(model, roundDir);
        return model;
    }

    private static boolean eventHasEnvelope(Map<String, Object> event) {
        for (String key : DOCUMENTED_ENVELOPE_KEYS) {
            if (event.containsKey(key)) return true;
        }
        return false;
    }

    private static boolean isEventOnly(Map<String, Object> event) {
        Object type = event.get("type");
        return type instanceof String name && (name.startsWith("turn.") || name.startsWith("item.")
                || name.startsWith("thread."));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> agentMessage(Map<String, Object> event) {
        if (event == null || !"item.completed".equals(event.get("type"))) return null;
        Object item = event.get("item");
        if (!(item instanceof Map<?, ?> map) || !"agent_message".equals(map.get("type"))) return null;
        Object text = map.get("text");
        if (!(text instanceof String body) || body.isBlank()) return null;
        try {
            return Json.parseObjectStrict(body);
        } catch (Json.JsonException ignored) {
            return null;
        }
    }

    private static ExtractedPayload payloadFromEnvelope(Map<String, Object> outer, byte[] rawDocument,
                                                        String modelReported) {
        for (String key : DOCUMENTED_ENVELOPE_KEYS) {
            if (!outer.containsKey(key)) continue;
            Object inner = outer.get(key);
            if (inner instanceof String text) {
                if (text.isBlank()) {
                    return new ExtractedPayload(false, null, modelReported,
                            "envelope field '" + key + "' is blank");
                }
                return new ExtractedPayload(true, text.getBytes(StandardCharsets.UTF_8), modelReported, null);
            }
            if (inner instanceof Map<?, ?>) {
                byte[] slice = rawJsonMember(rawDocument, key);
                if (slice == null) {
                    return new ExtractedPayload(false, null, modelReported,
                            "envelope field '" + key + "' could not be sliced from the raw document");
                }
                return new ExtractedPayload(true, slice, modelReported, null);
            }
            return new ExtractedPayload(false, null, modelReported,
                    "envelope field '" + key + "' must be a JSON object or JSON string");
        }
        return new ExtractedPayload(true, rawDocument, modelReported, null);
    }

    /** Explicit vendor field only. An echoed {@code model} or {@code modelUsage} key is not proof. */
    private static String explicitModelReported(Map<String, Object> envelope) {
        if (envelope.get("model_reported") instanceof String reported && !reported.isBlank()) {
            return reported.strip();
        }
        return null;
    }

    private static byte[] rawJsonMember(byte[] document, String key) {
        String text = new String(document, StandardCharsets.UTF_8);
        String needle = "\"" + key + "\"";
        int keyAt = text.indexOf(needle);
        if (keyAt < 0) return null;
        int colon = text.indexOf(':', keyAt + needle.length());
        if (colon < 0) return null;
        int start = colon + 1;
        while (start < text.length() && Character.isWhitespace(text.charAt(start))) start++;
        if (start >= text.length()) return null;
        char open = text.charAt(start);
        if (open != '{' && open != '[') return null;
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int index = start; index < text.length(); index++) {
            char current = text.charAt(index);
            if (inString) {
                if (escaped) escaped = false;
                else if (current == '\\') escaped = true;
                else if (current == '"') inString = false;
                continue;
            }
            if (current == '"') inString = true;
            else if (current == '{' || current == '[') depth++;
            else if (current == '}' || current == ']') {
                depth--;
                if (depth == 0) {
                    return text.substring(start, index + 1).getBytes(StandardCharsets.UTF_8);
                }
            }
        }
        return null;
    }

    private static Path realPathWithMissingSuffix(Path path) throws IOException {
        if (Files.notExists(path)) {
            Path parent = path.getParent();
            if (parent != null) return realPathWithMissingSuffix(parent).resolve(path.getFileName());
        }
        return path.toRealPath();
    }

    private static Path isolatedWorkDirectory(boolean allowRepoRead, Path projectRoot) throws IOException {
        if (allowRepoRead) return projectRoot;
        Path temp = Files.createTempDirectory("oseer-plan-review-");
        if (temp.toRealPath().startsWith(realPathWithMissingSuffix(projectRoot))) {
            Files.delete(temp);
            throw new IOException("the isolated plan-review temporary directory is inside the checkout");
        }
        return temp;
    }

    private static Path stageIsolatedInputs(Path workDir, Path promptSource, Path schemaSource,
                                            boolean allowRepoRead) throws IOException {
        if (allowRepoRead) return promptSource;
        Files.createDirectories(workDir);
        Path prompt = workDir.resolve("prompt.md");
        Files.copy(promptSource, prompt, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        if (schemaSource != null && Files.isRegularFile(schemaSource)) {
            Files.copy(schemaSource, workDir.resolve("schema.json"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        return prompt;
    }

    private static void deleteEphemeralWorkDir(Path workDir) {
        if (workDir == null) return;
        Path absolute = workDir.toAbsolutePath().normalize();
        Path temp = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize();
        if (!absolute.startsWith(temp) || !absolute.getFileName().toString().startsWith("oseer-plan-review-")) return;
        try (Stream<Path> walk = Files.walk(absolute)) {
            for (Path path : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (IOException ignored) {
            // The child already finished. A leftover temp directory does not keep the receipt.
        }
    }

    private static String reviewProfileFingerprint(Profile profile) {
        Map<String, Object> identity = new LinkedHashMap<>();
        identity.put("runner", profile.runner());
        identity.put("vendor", profile.independenceVendor());
        identity.put("model", profile.model());
        identity.put("effort", profile.effort());
        identity.put("command", profile.command());
        identity.put("args", profile.args());
        identity.put("authMode", profile.authMode());
        identity.put("cliService", profile.cliService() == null ? null
                : List.of(profile.cliService().service(), profile.cliService().account()));
        identity.put("mcpConfig", profile.mcpConfig());
        identity.put("promptDelivery", profile.promptDelivery());
        identity.put("connection", profile.apiConnection() == null ? null : profile.apiFingerprint());
        return PlanReviewBundle.sha256Hex(PlanReviewBundle.canonicalJsonBytes(identity));
    }

    private record Provenance(String assurance, String status, String detail) {}

    /**
     * Model taken from the argv oseer executed ({@code -m} / {@code --model}), not from the
     * review JSON. Codex and agy accept that flag and do not echo the served model.
     */
    static String launchModel(List<String> command) {
        if (command == null) return null;
        for (int index = command.size() - 1; index >= 1; index--) {
            String arg = command.get(index);
            if (arg == null) continue;
            if ("-m".equals(arg) || "--model".equals(arg)) {
                if (index + 1 < command.size()) {
                    String value = command.get(index + 1);
                    if (value != null && !value.isBlank() && !value.startsWith("-")) return value.strip();
                }
            } else if (arg.startsWith("--model=")) {
                String value = arg.substring("--model=".length()).strip();
                if (!value.isBlank()) return value;
            }
        }
        return null;
    }

    private static Provenance modelProvenance(Profile profile, String modelReported, String sessionModel) {
        String declaredModel = profile.model();
        if (modelReported != null && declaredModel != null && !modelsMatch(declaredModel, modelReported)) {
            return new Provenance("unproven", "model_mismatch",
                    "profile '" + profile.name() + "' declared '" + declaredModel + "' but the result reported '"
                            + modelReported + "'");
        }
        if (sessionModel != null && (declaredModel != null && !modelsMatch(declaredModel, sessionModel)
                || modelReported != null && !modelsMatch(modelReported, sessionModel))) {
            return new Provenance("unproven", "session_model_mismatch",
                    "profile '" + profile.name() + "' received conflicting session model '" + sessionModel + "'");
        }
        if (modelReported == null) {
            return new Provenance("unproven", sessionModel == null ? "missing_model_reported" : "session_model_only",
                    "profile '" + profile.name() + "' did not report the model in the completed response"
                            + (sessionModel == null ? "" : " (session model '" + sessionModel + "')"));
        }
        return null;
    }

    private static Provenance evaluateProvenance(
            Profile profile, String modelReported, String sessionModel, String authorVendor) {
        Provenance unproven = modelProvenance(profile, modelReported, sessionModel);
        if (unproven != null) return unproven;
        if (authorVendor == null || authorVendor.isBlank() || "unknown".equals(authorVendor)) {
            return new Provenance("unproven", "author_vendor_unknown",
                    "author vendor is unknown, so cross-vendor independence cannot be proved");
        }
        String reviewerVendor = Profile.canonicalVendor(profile.independenceVendor());
        if (reviewerVendor == null || reviewerVendor.isBlank() || "unknown".equals(reviewerVendor)) {
            return new Provenance("unproven", "reviewer_vendor_unknown",
                    "reviewer vendor is unknown, so cross-vendor independence cannot be proved");
        }
        if (Profile.canonicalVendor(authorVendor).equals(reviewerVendor)) {
            return new Provenance("same_vendor_unverified", "same_vendor",
                    "author vendor '" + authorVendor + "' matches reviewer vendor '" + reviewerVendor + "'");
        }
        return new Provenance("independent", "verified_independent", "verified independent cross-vendor review");
    }

    private static boolean modelsMatch(String declared, String reported) {
        return declared.strip().toLowerCase(Locale.ROOT).equals(reported.strip().toLowerCase(Locale.ROOT));
    }

    private static Set<String> scrubbedEnvFor(Profile profile, Set<String> extraScrubbed) {
        if (!profile.isSubscriptionAuth()) return Set.of();
        Set<String> vars = new LinkedHashSet<>(SUBSCRIPTION_SCRUBBED_API_KEYS);
        if (extraScrubbed != null) {
            for (String v : extraScrubbed) {
                if (v != null && !v.isBlank()) vars.add(v.strip());
            }
        }
        return Set.copyOf(vars);
    }

    private static PlanReviewStore.OperationResult recordHoldDiagnostic(
            Path roundDir, String runId, int round, int maxRounds, boolean r2EnabledAndFunded,
            PlanReviewStore.LoadedExport loaded, List<Map<String, Object>> diagnostics,
            Instant settledAt, String layer, String code, List<String> errors,
            byte[] rawStdout, String profileName) throws IOException {
        Map<String, Object> diag = new LinkedHashMap<>();
        diag.put("importedAt", settledAt.toString());
        diag.put("layer", layer);
        diag.put("slot", "reviewer");
        diag.put("profile", profileName);
        diag.put("rawBytesSha256", PlanReviewBundle.sha256Hex(rawStdout));
        diag.put("errors", errors);
        PlanReviewStore.saveDiagnostic(roundDir, diagnostics.size() + 1, diag);
        List<Map<String, Object>> updated = PlanReviewStore.loadDiagnostics(roundDir);
        PlanReviewEvaluator.Evaluation holdEval = PlanReviewEvaluator.evaluate(
                new PlanReviewEvaluator.Input(true, true, List.of(), updated.size(),
                        round, maxRounds, r2EnabledAndFunded));
        PlanReviewStore.BriefPaths briefs = PlanReviewStore.writeBriefs(
                roundDir, runId, round, loaded.contextManifest(), loaded.assignment(),
                loaded.origin(), holdEval, List.of(), updated);
        return buildOutcome(false, code, String.join("; ", errors),
                runId, round, holdEval, List.of(), briefs, null);
    }

    private static PlanReviewStore.OperationResult buildOutcome(
            boolean ok, String code, String message, String runId, int round,
            PlanReviewEvaluator.Evaluation evaluation, List<Map<String, Object>> receipts,
            PlanReviewStore.BriefPaths briefs, Map<String, Object> extra) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("ok", ok);
        report.put("code", code);
        if (message != null) report.put("message", message);
        report.put("run_id", runId);
        report.put("round", (long) round);
        report.put("status", evaluation.status().name());
        report.put("reason", evaluation.reason());
        report.put("conflict", evaluation.conflict());
        report.put("receipt_count", (long) receipts.size());
        report.put("evaluation", evaluation.toMap());
        if (briefs != null) {
            report.put("brief_markdown", briefs.markdown().toString());
            report.put("brief_json", briefs.json().toString());
        }
        if (extra != null) report.putAll(extra);
        return new PlanReviewStore.OperationResult(ok, code, message, report);
    }

    private static PlanReviewStore.OperationResult buildHoldOnly(
            String runId, int round, String code, String message) {
        PlanReviewEvaluator.Evaluation hold = PlanReviewEvaluator.evaluate(
                new PlanReviewEvaluator.Input(true, true, List.of(), 0, round, 2, false));
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("ok", false);
        report.put("code", code);
        report.put("message", message);
        report.put("run_id", runId);
        report.put("round", (long) round);
        report.put("status", hold.status().name());
        report.put("reason", hold.reason());
        report.put("evaluation", hold.toMap());
        return new PlanReviewStore.OperationResult(false, code, message, report);
    }

    private static String truncate(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max) + "...";
    }
}
