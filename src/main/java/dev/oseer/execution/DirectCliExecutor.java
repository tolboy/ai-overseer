package dev.oseer.execution;

import dev.oseer.config.Profile;
import dev.oseer.core.Platform;
import dev.oseer.core.Preconditions;
import dev.oseer.git.GitRepository;
import dev.oseer.process.ProcessRunner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Runs a vendor CLI directly. Coordinates command construction ({@link CliCommandBuilder}),
 * streaming protocol parsing ({@link CliProtocolParser}), and outcome/failure classification
 * ({@link CliOutcomeClassifier}) while guaranteeing raw transcript persistence, read-only
 * content fingerprinting, argv-only dispatch, and schema enforcement.
 */
public final class DirectCliExecutor implements RoleExecutor {

    private static final int PREVIEW_BYTES = 256 * 1024;

    /** Former transcript cap, retained for source-compatible capture regression fixtures. */
    public static final int STDOUT_CAPTURE_BYTES = CliProtocolParser.MAX_PROTOCOL_CHARS;

    private final ProcessRunner processes;
    private final GitRepository git;

    public DirectCliExecutor(ProcessRunner processes, GitRepository git) {
        this.processes = Preconditions.requireNonNull(processes, "processes");
        this.git = Preconditions.requireNonNull(git, "git");
    }

    @Override
    public Result execute(Request request) throws Exception {
        return execute(request, null);
    }

    @Override
    public Result execute(Request request, Consumer<ExecutionActivity.Update> activity) throws Exception {
        Preconditions.requireNonNull(request, "request");
        Profile profile = request.profile();
        Path runDirectory = request.runDirectory();

        Map<String, Object> evidence = initialEvidence(request, profile);
        String mergeBase = request.diffBaseCommit() != null
                ? request.diffBaseCommit() : git.mergeBase(request.task().baseRef());
        String fingerprintBefore = profile.readOnly() ? git.fingerprint(mergeBase) : null;

        CliCommandBuilder.BuiltCommand built = CliCommandBuilder.build(request, runDirectory);
        GrokIsolation.Plan isolation = GrokIsolation.plan(profile, built.command());
        if (!isolation.evidence().isEmpty()) evidence.put("vendor_isolation", isolation.evidence());
        if (isolation.refusal() != null) {
            evidence.put("failure", isolation.refusal());
            // Refused before launch: nothing ran, so nothing is charged.
            evidence.put("vendor_turn_started", false);
            return new Result(false, isolation.refusal(), Duration.ZERO, "", null, evidence);
        }
        if (isolation.command() != built.command()) {
            List<String> sanitized = new java.util.ArrayList<>(built.sanitizedCommand());
            sanitized.addAll(Math.min(isolation.insertedAt(), sanitized.size()), isolation.inserted());
            built = new CliCommandBuilder.BuiltCommand(isolation.command(), built.attached(),
                    built.attachmentsOffered(), List.copyOf(sanitized), built.stdinText(), built.deliverabilityCheck());
        }
        ProcessRunner vendorProcesses = isolation.environment().isEmpty()
                ? processes : processes.withEnvironment(isolation.environment());
        evidence.put("attachments", built.attached());
        evidence.put("attachments_offered", built.attachmentsOffered());
        if (profile.vision() != null) {
            evidence.put("vision_delivery", profile.vision().delivery());
            evidence.put("vision_verified", profile.hasVerifiedVision());
        }
        evidence.put("command", built.sanitizedCommand());
        evidence.put("prompt_delivery", profile.promptDelivery());
        evidence.put("argument_delivery_check", built.deliverabilityCheck());
        if (!built.deliverable()) {
            evidence.put("failure", "role_prompt_undeliverable");
            return new Result(false, "role_prompt_undeliverable", Duration.ZERO, "", null, evidence);
        }

        Path rawDirectory = runDirectory.resolve("raw");
        Files.createDirectories(rawDirectory);
        Path stdoutFile = rawDirectory.resolve(request.evidenceName() + ".stdout.txt");
        Path stderrFile = rawDirectory.resolve(request.evidenceName() + ".stderr.txt");
        evidence.put("raw_stdout", Platform.relativePortablePath(runDirectory, stdoutFile));
        evidence.put("raw_stderr", Platform.relativePortablePath(runDirectory, stderrFile));

        ProcessRunner.Result process;
        try (LiveCliOutput live = LiveCliOutput.follow(stdoutFile, stderrFile, activity)) {
            Objects.requireNonNull(live);
            java.util.function.LongSupplier extraActivity = null;
            boolean progressProbe = false;
            if (GrokIsolation.applies(profile)) {
                progressProbe = true;
                GrokSessionActivity session = new GrokSessionActivity(request.projectRoot());
                extraActivity = sessionProgress(session::activityNanos, activity);
                evidence.put("grok_session_root", session.sessionRoot().toString());
            } else if (!Profile.streamsProgress(built.command())) {
                // Narration only: a buffered JSON envelope must not read "no output yet" for 12 minutes
                // while the CLI works. It does not take part in stall detection.
                extraActivity = processBusy(activity);
            }
            process = vendorProcesses.runVendor(built.command(), request.projectRoot(),
                    Duration.ofMinutes(profile.wallClockMinutes()), PREVIEW_BYTES, built.stdinText(),
                    stdoutFile, stderrFile, ProcessRunner.DEFAULT_RAW_BYTES,
                    profile.stallTimeout(progressProbe || Profile.streamsProgress(built.command())),
                    extraActivity);
        } catch (ProcessRunner.CaptureException incomplete) {
            recordEffortTransmission(profile, evidence);
            String code = incomplete.settled() ? "role_output_capture_failed" : "role_process_unsettled";
            evidence.put("failure", code);
            evidence.put("process_tree_settled", incomplete.settled());
            evidence.put("raw_capture_complete", false);
            evidence.put("capture_error", incomplete.getMessage());
            return new Result(false, code, Duration.ZERO, "", null, evidence);
        } catch (IOException cannotStart) {
            evidence.put("failure", "role_command_failed");
            evidence.put("exit_code", -1L);
            evidence.put("process_tree_settled", true);
            evidence.put("start_error", String.valueOf(cannotStart.getMessage()));
            evidence.put("raw_capture_complete", false);
            return new Result(false, "role_command_failed", Duration.ZERO, "", null, evidence);
        }

        recordEffortTransmission(profile, evidence);
        recordProcessEvidence(process, stdoutFile, stderrFile, evidence);
        Duration duration = Duration.ofMillis(process.durationMillis());

        CliProtocolParser.Protocol protocol = CliProtocolParser.readProtocol(
                stdoutFile, evidence, profile.quotaSignatures(), false);
        CliProtocolParser.Protocol stderrProtocol = CliProtocolParser.readProtocol(
                stderrFile, new LinkedHashMap<>(), profile.quotaSignatures(), true);
        QuotaSignal.Detection retainedQuota = CliProtocolParser.strongerQuota(
                protocol.quota(), stderrProtocol.quota());
        VendorAvailability.Detection retainedUnavailable = protocol.unavailable().matched()
                ? protocol.unavailable() : stderrProtocol.unavailable();
        boolean retainedTurns = protocol.turnsExhausted() || stderrProtocol.turnsExhausted();
        evidence.put("protocol_objects_omitted", protocol.omittedObjects());
        evidence.put("protocol_object_limit_chars", CliProtocolParser.MAX_PROTOCOL_CHARS);
        noteModelMismatch(profile, evidence);

        if (process.outputLimitExceeded()) {
            evidence.put("failure", "role_output_limit_exceeded");
            return new Result(false, "role_output_limit_exceeded", duration, process.stdout(), null, evidence);
        }

        if (profile.readOnly()) {
            Result readOnlyViolation = verifyReadOnly(mergeBase, fingerprintBefore, duration, process, evidence);
            if (readOnlyViolation != null) return readOnlyViolation;
        }

        return CliOutcomeClassifier.classify(request, process, duration, protocol,
                retainedQuota, retainedUnavailable, retainedTurns, evidence);
    }

    private static Map<String, Object> initialEvidence(Request request, Profile profile) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("role", request.role());
        evidence.put("profile", profile.name());
        evidence.put("vendor", profile.vendor());
        evidence.put("model", profile.model());
        evidence.put("effort_requested", profile.effort());
        evidence.put("effort_transmitted", null);
        evidence.put("effort_reported", null);
        evidence.put("effort_delivery", "cli_argument_template");
        evidence.put("effort_transmission", profile.effort() == null ? "not_requested" : "not_sent");
        evidence.put("effort_verification", "not_reported_by_provider");
        evidence.put("read_only", profile.readOnly());
        return evidence;
    }

    private static void recordProcessEvidence(ProcessRunner.Result process, Path stdoutFile,
                                              Path stderrFile, Map<String, Object> evidence) throws IOException {
        evidence.put("raw_capture_complete", !process.outputLimitExceeded());
        evidence.put("process_tree_settled", true);
        evidence.put("raw_limit_bytes_per_stream", ProcessRunner.DEFAULT_RAW_BYTES);
        evidence.put("raw_stdout_bytes", Files.size(stdoutFile));
        evidence.put("raw_stderr_bytes", Files.size(stderrFile));
        evidence.put("stdout_truncated", process.stdoutTruncated());
        evidence.put("stderr_truncated", process.stderrTruncated());
        evidence.put("capture_preview", "head_and_tail");
        evidence.put("exit_code", (long) process.exitCode());
        evidence.put("timed_out", process.timedOut());
        evidence.put("stalled", process.stalled());
        evidence.put("duration_millis", process.durationMillis());
    }

    private Result verifyReadOnly(String mergeBase, String fingerprintBefore, Duration duration,
                                  ProcessRunner.Result process, Map<String, Object> evidence) throws Exception {
        String fingerprintAfter = git.fingerprint(mergeBase);
        boolean unchanged = fingerprintBefore.equals(fingerprintAfter);
        Map<String, Object> check = new LinkedHashMap<>();
        check.put("method", "worktree_content_fingerprint");
        check.put("covers", "tracked edits, deletes, renames and untracked file contents");
        check.put("does_not_cover", "paths ignored by .gitignore");
        check.put("matched", unchanged);
        evidence.put("read_only_check", check);
        if (!unchanged) {
            evidence.put("failure", "role_violated_read_only");
            return new Result(false, "role_violated_read_only", duration, process.stdout(), null, evidence);
        }
        return null;
    }

    private static void recordEffortTransmission(Profile profile, Map<String, Object> evidence) {
        if (profile.effort() != null && profile.args().stream().anyMatch(arg -> arg.contains("{{effort}}"))) {
            evidence.put("effort_transmitted", profile.effort());
            evidence.put("effort_transmission", "sent");
        }
    }

    // ---- Public & package-private compatibility facades ----

    public static boolean turnsExhausted(String stdout, String stderr) {
        return CliProtocolParser.turnsExhausted(stdout, stderr);
    }

    public static String semanticFailure(String role, Map<String, Object> artifact) {
        return CliOutcomeClassifier.semanticFailure(role, artifact);
    }

    static int deriveFindingMessages(Map<String, Object> artifact) {
        return CliOutcomeClassifier.deriveFindingMessages(artifact);
    }

    static List<String> schemaErrors(Profile profile, Request request, Map<String, Object> artifact)
            throws Exception {
        return CliOutcomeClassifier.schemaErrors(profile, request, artifact);
    }

    public static Map<String, Object> deliverabilityCheck(List<String> command) {
        return CliCommandBuilder.deliverabilityCheck(command);
    }

    public static String resolveExecutable(String command, Path workingDirectory) {
        return CliCommandBuilder.resolveExecutable(command, workingDirectory, Duration.ofSeconds(10));
    }

    public static String resolveExecutable(String command, Path workingDirectory, Duration lookupTimeout) {
        return CliCommandBuilder.resolveExecutable(command, workingDirectory, lookupTimeout);
    }

    static boolean earlierTurnSuperseded(String stdout) {
        return CliProtocolParser.earlierTurnSuperseded(stdout);
    }

    public static Map<String, Object> extractJsonlAgentMessage(String stdout) {
        return CliProtocolParser.extractJsonlAgentMessage(stdout);
    }

    static boolean isEventEnvelope(Map<String, Object> candidate) {
        return CliProtocolParser.isEventEnvelope(candidate);
    }

    public static Map<String, Object> unwrap(Map<String, Object> envelope) {
        return CliProtocolParser.unwrap(envelope);
    }

    public static void noteModelMismatch(Profile profile, Map<String, Object> evidence) {
        CliProtocolParser.noteModelMismatch(profile, evidence);
    }

    public static void collectTelemetry(Map<String, Object> envelope, Map<String, Object> evidence) {
        CliProtocolParser.collectTelemetry(envelope, evidence);
    }

    /**
     * The stall probe, plus a projection event each time the session log moves, so the
     * narration can say "session log grew 40s ago" instead of only "still working"
     * while Grok's pipes stay empty (L15). The sink is lossy and guarded.
     */
    public static ProcessRunner.ProcessCpu processBusy(Consumer<ExecutionActivity.Update> sink) {
        return new ProcessRunner.ProcessCpu() {
            private Duration previous;
            @Override public long getAsLong() { return Long.MIN_VALUE; }
            @Override public void cpu(Duration total) {
                if (previous != null && total.compareTo(previous) > 0 && sink != null) {
                    try { sink.accept(ExecutionActivity.Update.of(ExecutionActivity.Kind.PROCESS_BUSY)); }
                    catch (RuntimeException ignored) { }
                }
                previous = total;
            }
        };
    }

    public static java.util.function.LongSupplier sessionProgress(java.util.function.LongSupplier probe,
                                                         Consumer<ExecutionActivity.Update> sink) {
        long[] seen = {Long.MIN_VALUE};
        return () -> {
            long at = probe.getAsLong();
            if (seen[0] != Long.MIN_VALUE && at != seen[0] && sink != null) {
                try { sink.accept(ExecutionActivity.Update.of(ExecutionActivity.Kind.SESSION_PROGRESS)); }
                catch (RuntimeException ignored) { }
            }
            seen[0] = at;
            return at;
        };
    }
}
