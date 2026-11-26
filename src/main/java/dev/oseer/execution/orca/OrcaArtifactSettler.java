package dev.oseer.execution.orca;

import dev.oseer.config.Profile;
import dev.oseer.core.Maps;
import dev.oseer.core.Platform;
import dev.oseer.execution.DirectCliExecutor;
import dev.oseer.execution.QuotaSignal;
import dev.oseer.execution.RoleExecutor;
import dev.oseer.git.GitRepository;
import dev.oseer.json.Json;
import dev.oseer.json.Schema;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static dev.oseer.execution.orca.OrcaClient.tail;

/**
 * Settles finished Orca worker outputs: raw transcript capture, read-only fingerprint verification,
 * artifact extraction/schema validation, telemetry collection, and launch formatting helpers.
 */
final class OrcaArtifactSettler {

    private OrcaArtifactSettler() {}

    static RoleExecutor.Result settle(
            RoleExecutor.Request request,
            GitRepository git,
            String mergeBase,
            String fingerprintBefore,
            boolean resuming,
            boolean lifecycleAccounted,
            boolean deliveryAccounted,
            OrcaSettlement.Outcome settlement,
            OrcaClient.Rpc transcript,
            OrcaClient.Rpc started,
            long deadline,
            Map<String, Object> evidence) throws Exception {
        Profile profile = request.profile();
        String raw = transcript != null ? transcript.stdout() : started == null ? "" : started.stdout();
        writeRaw(request, raw, transcript == null ? "" : transcript.stderr());
        if (transcript != null) {
            evidence.put("raw_stdout", "raw/" + request.evidenceName() + ".stdout.txt");
        }

        if (profile.readOnly()) {
            String fingerprintAfter = git.fingerprint(mergeBase);
            boolean unchanged = fingerprintBefore.equals(fingerprintAfter);
            Map<String, Object> check = new LinkedHashMap<>();
            check.put("method", "worktree_content_fingerprint");
            check.put("covers", "tracked edits, deletes, renames and untracked file contents");
            check.put("does_not_cover", "paths ignored by .gitignore");
            check.put("since", resuming ? "worker_start" : "role_start");
            check.put("matched", unchanged);
            evidence.put("read_only_check", check);
            if (!unchanged) {
                return fail("role_violated_read_only", evidence, elapsed(deadline, profile), raw);
            }
        }

        if (!lifecycleAccounted || !deliveryAccounted) {
            evidence.putIfAbsent("resolution", "Orca did not account for the previous worker "
                    + "lifecycle; no retry or later stage may share this worktree yet");
            return fail("role_orca_lifecycle_unaccounted", evidence, elapsed(deadline, profile), raw);
        }

        Duration duration = elapsed(deadline, profile);
        String stderr = transcript == null ? "" : transcript.stderr();
        if (settlement.kind() == OrcaSettlement.Kind.ESCALATED
                || settlement.kind() == OrcaSettlement.Kind.FAILED) {
            RoleExecutor.Result quota = quotaFailure(profile, raw, stderr, duration, evidence);
            if (quota != null) return quota;
            evidence.put("settlement_kind", settlement.kind().name().toLowerCase(Locale.ROOT));
            return fail("role_orca_reported_failure", evidence, duration, raw);
        }
        if (settlement.kind() != OrcaSettlement.Kind.COMPLETED) {
            String failure = remaining(deadline).isZero() || remaining(deadline).isNegative()
                    ? "role_orca_timeout" : "role_orca_unsettled";
            evidence.put("resolution", "unobserved".equals(evidence.get("worker_turn"))
                    ? "Orca never saw this worker's first turn start (no heartbeat, no working "
                            + "status, worker still start_unknown) and no worker_done arrived; "
                            + "agent_screen_tail is the agent's last screen before the fence"
                    : "Orca did not prove worker_done for this dispatch; terminal "
                            + "text is not treated as completion");
            return fail(failure, evidence, duration, raw);
        }

        Map<String, Object> artifact = artifactFrom(settlement.payload(), raw);
        if (artifact == null) {
            RoleExecutor.Result quota = quotaFailure(profile, raw, stderr, duration, evidence);
            if (quota != null) return quota;
            evidence.put("stdout_tail", tail(raw, 2000));
            return fail("role_artifact_unparseable", evidence, duration, raw);
        }
        artifact.putIfAbsent("role", request.role());
        artifact.putIfAbsent("task_id", request.task().id());
        artifact.putIfAbsent("run_id", request.runId());

        List<String> missing = new ArrayList<>();
        for (String field : profile.requiredArtifactFields()) {
            if (!artifact.containsKey(field)) missing.add(field);
        }
        if (!missing.isEmpty()) {
            evidence.put("missing_fields", missing);
            return fail("role_artifact_incomplete", evidence, duration, raw);
        }
        List<String> errors = schemaErrors(profile, request, artifact);
        if (!errors.isEmpty()) {
            evidence.put("schema_errors", errors.stream().limit(40).toList());
            return fail("role_artifact_schema_violation", evidence, duration, raw);
        }
        String semantic = DirectCliExecutor.semanticFailure(request.role(), artifact);
        if (semantic != null) {
            evidence.put("failure", semantic);
            evidence.put("artifact_status", artifact.get("status"));
            return new RoleExecutor.Result(false, semantic, duration, raw, artifact, evidence);
        }
        DirectCliExecutor.collectTelemetry(artifact, evidence);
        evidence.put("verdict", artifact.get("verdict"));
        return new RoleExecutor.Result(true, "ok", duration, raw, artifact, evidence);
    }

    static void writeRaw(RoleExecutor.Request request, String stdout, String stderr) throws Exception {
        Path rawDirectory = request.runDirectory().resolve("raw");
        Files.createDirectories(rawDirectory);
        Files.writeString(rawDirectory.resolve(request.evidenceName() + ".stdout.txt"),
                stdout == null ? "" : stdout, StandardCharsets.UTF_8);
        Files.writeString(rawDirectory.resolve(request.evidenceName() + ".stderr.txt"),
                stderr == null ? "" : stderr, StandardCharsets.UTF_8);
    }

    static Map<String, Object> artifactFrom(Map<String, Object> payload, String raw) {
        Object nested = payload == null ? null : payload.get("oseer_artifact");
        if (nested instanceof Map<?, ?> map) {
            Map<String, Object> artifact = Maps.copyMap(map);
            if (looksLikeArtifact(artifact)) return artifact;
        }
        if (nested instanceof String text) {
            Map<String, Object> artifact = DirectCliExecutor.unwrap(Json.findLastObject(text));
            if (looksLikeArtifact(artifact)) return artifact;
        }
        Map<String, Object> fromPayload = DirectCliExecutor.unwrap(payload);
        if (looksLikeArtifact(fromPayload)) return fromPayload;
        return DirectCliExecutor.unwrap(Json.findLastObject(raw));
    }

    static String oneLineSpec(RoleExecutor.Request request) {
        String prompt = Platform.normalizeSeparators(request.promptFile().toAbsolutePath().normalize().toString());
        StringBuilder spec = new StringBuilder();
        spec.append("Overseer role ").append(request.role())
                .append(" for task ").append(request.task().id())
                .append(". Read and follow UTF-8 prompt file ").append(prompt)
                .append(" in this worktree. Send worker_done exactly once with explicit outcome; ")
                .append("put the exact JSON artifact required by that prompt in payload key oseer_artifact.");
        if (request.profile().readOnly()) {
            spec.append(" This role is read-only: do not edit, create or delete project files. "
                    + "Overseer rejects results if the worktree content fingerprint changes.");
        }
        if (request.attachments() != null && !request.attachments().isEmpty()) {
            spec.append(" Image evidence paths are listed in the prompt; open every one with the agent's image tool.");
        }
        return spec.toString().replace('\r', ' ').replace('\n', ' ');
    }

    static String workerRowTitle(RoleExecutor.Request request, Profile profile) {
        return title(profile.vendor() + " " + request.role() + " - " + request.task().id());
    }

    static String selectorArgument(String selector) {
        if (selector == null) return "current";
        if (selector.startsWith("id:") || selector.startsWith("path:")
                || selector.startsWith("name:") || selector.startsWith("branch:")
                || selector.equals("current") || selector.equals("active")) {
            return selector;
        }
        return selector.contains("::") ? "id:" + selector : selector;
    }

    static String title(String raw) {
        String oneLine = raw == null ? "oseer" : raw.replace('\r', ' ').replace('\n', ' ').strip();
        return oneLine.length() <= 80 ? oneLine : oneLine.substring(0, 80);
    }

    static RoleExecutor.Result quotaFailure(Profile profile, String stdout, String stderr,
                                            Duration duration, Map<String, Object> evidence) {
        QuotaSignal.Detection detection = QuotaSignal.detect(profile.quotaSignatures(), stdout, stderr);
        if (!detection.matched()) return null;
        evidence.put("failure", detection.roleCode());
        evidence.put("quota", detection.report());
        evidence.put("stderr_tail", tail(stderr, 2000));
        evidence.put("stdout_tail", tail(stdout, 2000));
        return new RoleExecutor.Result(false, detection.roleCode(), duration, stdout, null, evidence);
    }

    static RoleExecutor.Result fail(String code, Map<String, Object> evidence, Duration duration, String raw) {
        evidence.putIfAbsent("failure", code);
        return new RoleExecutor.Result(false, code, duration, raw == null ? "" : raw, null, evidence);
    }

    static Duration remaining(long deadlineNanos) {
        long left = deadlineNanos - System.nanoTime();
        return left <= 0 ? Duration.ZERO : Duration.ofNanos(left);
    }

    static Duration elapsed(long deadlineNanos, Profile profile) {
        Duration budget = Duration.ofMinutes(profile.wallClockMinutes());
        Duration used = budget.minus(remaining(deadlineNanos));
        return used.isNegative() ? Duration.ZERO : used;
    }

    static String string(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    static void recordEffortTransmission(Profile profile, Map<String, Object> evidence) {
        if (profile.effort() != null) {
            evidence.put("effort_transmitted", profile.effort());
            evidence.put("effort_transmission", "sent");
        }
    }

    private static boolean looksLikeArtifact(Map<String, Object> candidate) {
        return candidate != null && (candidate.containsKey("status")
                || candidate.containsKey("verdict")
                || candidate.containsKey("summary")
                || candidate.containsKey("files_changed"));
    }

    private static List<String> schemaErrors(Profile profile, RoleExecutor.Request request,
                                             Map<String, Object> artifact) throws Exception {
        boolean mustCheck = profile.enforceSchema() || "planner".equals(request.role());
        if (!mustCheck || request.schemaFile() == null || !Files.isRegularFile(request.schemaFile())) {
            return List.of();
        }
        Object schema = Json.parse(Files.readString(request.schemaFile()));
        return Schema.validate(artifact, schema);
    }
}
