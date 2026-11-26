package dev.oseer.execution;

import dev.oseer.config.Profile;
import dev.oseer.json.Json;
import dev.oseer.json.Schema;
import dev.oseer.process.ProcessRunner;

import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Classifies a completed vendor CLI execution into a verified artifact outcome or a named
 * infrastructure/quota/turn-ceiling/schema failure.
 */
final class CliOutcomeClassifier {

    private CliOutcomeClassifier() {}

    static RoleExecutor.Result classify(
            RoleExecutor.Request request,
            ProcessRunner.Result process,
            Duration duration,
            CliProtocolParser.Protocol protocol,
            QuotaSignal.Detection retainedQuota,
            VendorAvailability.Detection retainedUnavailable,
            boolean retainedTurns,
            Map<String, Object> evidence) throws Exception {
        Profile profile = request.profile();
        Map<String, Object> artifact = CliProtocolParser.readArtifact(protocol.agentMessage(), protocol.envelope());
        if (artifact != null) {
            artifact.putIfAbsent("role", request.role());
            artifact.putIfAbsent("task_id", request.task().id());
            artifact.putIfAbsent("run_id", request.runId());
            int derived = deriveFindingMessages(artifact);
            if (derived > 0) evidence.put("finding_messages_derived", derived);
            List<String> missing = missingFields(profile, artifact);
            List<String> schemaProblems = missing.isEmpty()
                    ? schemaErrors(profile, request, artifact) : List.of();
            if (missing.isEmpty() && schemaProblems.isEmpty()) {
                if (protocol.superseded() && (process.exitCode() != 0 || process.timedOut()
                        || process.stalled() || protocol.turnFailed())) {
                    return rejectedStaleArtifact(request, process, duration, evidence,
                            retainedQuota, retainedUnavailable, retainedTurns);
                }
                String semantic = semanticFailure(request.role(), artifact);
                if (semantic != null) {
                    evidence.put("failure", semantic);
                    evidence.put("artifact_status", artifact.get("status"));
                    return new RoleExecutor.Result(false, semantic, duration, process.stdout(), artifact, evidence);
                }
                evidence.put("verdict", artifact.get("verdict"));
                return new RoleExecutor.Result(true, "ok", duration, process.stdout(), artifact, evidence);
            }
            if (process.stalled()) {
                evidence.put("failure", "role_stalled");
                return new RoleExecutor.Result(false, "role_stalled", duration, process.stdout(), null, evidence);
            }
            if (process.timedOut()) {
                evidence.put("failure", "role_timeout");
                if (!missing.isEmpty()) {
                    evidence.put("missing_fields", missing);
                    evidence.put("received_keys", new ArrayList<>(artifact.keySet()));
                } else if (!schemaProblems.isEmpty()) {
                    evidence.put("schema_errors", schemaProblems.stream().limit(40).toList());
                }
                return new RoleExecutor.Result(false, "role_timeout", duration, process.stdout(), null, evidence);
            }
            if (process.exitCode() == 0) {
                if (!missing.isEmpty()) {
                    RoleExecutor.Result quota = quotaFailure(process, duration, evidence, retainedQuota);
                    if (quota != null) return quota;
                    RoleExecutor.Result unavailable = vendorUnavailableFailure(process, duration, evidence,
                            retainedUnavailable);
                    if (unavailable != null) return unavailable;
                    evidence.put("failure", "role_artifact_incomplete");
                    evidence.put("missing_fields", missing);
                    evidence.put("received_keys", new ArrayList<>(artifact.keySet()));
                    return new RoleExecutor.Result(false, "role_artifact_incomplete",
                            duration, process.stdout(), null, evidence);
                }
                evidence.put("failure", "role_artifact_schema_violation");
                evidence.put("schema_errors", schemaProblems.stream().limit(40).toList());
                return new RoleExecutor.Result(false, "role_artifact_schema_violation",
                        duration, process.stdout(), null, evidence);
            }
        }

        if (process.stalled()) {
            evidence.put("failure", "role_stalled");
            return new RoleExecutor.Result(false, "role_stalled", duration, process.stdout(), null, evidence);
        }
        if (process.timedOut()) {
            evidence.put("failure", "role_timeout");
            return new RoleExecutor.Result(false, "role_timeout", duration, process.stdout(), null, evidence);
        }

        RoleExecutor.Result quota = quotaFailure(process, duration, evidence, retainedQuota);
        if (quota != null) return quota;
        RoleExecutor.Result ceiling = turnCeilingFailure(profile, process, duration, evidence, retainedTurns);
        if (ceiling != null) return ceiling;
        RoleExecutor.Result unavailable = vendorUnavailableFailure(process, duration, evidence, retainedUnavailable);
        if (unavailable != null) return unavailable;

        if (process.exitCode() != 0) {
            evidence.put("failure", "role_command_failed");
            evidence.put("stderr_tail", tail(process.stderr(), 2000));
            evidence.put("stdout_tail", tail(process.stdout(), 2000));
            return new RoleExecutor.Result(false, "role_command_failed", duration, process.stdout(), null, evidence);
        }
        evidence.put("failure", "role_artifact_unparseable");
        evidence.put("stdout_tail", tail(process.stdout(), 2000));
        return new RoleExecutor.Result(false, "role_artifact_unparseable", duration, process.stdout(), null, evidence);
    }

    static boolean turnsExhausted(String stdout, String stderr) {
        String haystack = ((stderr == null ? "" : stderr) + "\n" + stdoutTail(stdout))
                .toLowerCase(Locale.ROOT);
        return haystack.contains("max turns reached")
                || haystack.contains("maximum number of turns")
                || haystack.contains("max_turns exceeded")
                || haystack.contains("error_max_turns");
    }

    static String semanticFailure(String role, Map<String, Object> artifact) {
        Object status = artifact == null ? null : artifact.get("status");
        if (!(status instanceof String value)) return null;
        String normalized = value.toLowerCase(Locale.ROOT);
        if ("blocked".equals(normalized)) return "role_reported_blocked";
        if ("aborted".equals(normalized) || "failed".equals(normalized)
                || "cancelled".equals(normalized) || "canceled".equals(normalized)) {
            return "role_reported_" + normalized;
        }
        return null;
    }

    static int deriveFindingMessages(Map<String, Object> artifact) {
        if (artifact == null || !(artifact.get("findings") instanceof List<?> findings)) return 0;
        int derived = 0;
        for (Object item : findings) {
            if (!(item instanceof Map<?, ?> raw)) continue;
            Object message = raw.get("message");
            if (message instanceof String text && !text.isBlank()) continue;
            for (String source : List.of("actual", "scenario", "expected")) {
                if (raw.get(source) instanceof String text && !text.isBlank()) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> finding = (Map<String, Object>) raw;
                    finding.put("message", text);
                    derived++;
                    break;
                }
            }
        }
        return derived;
    }

    static List<String> schemaErrors(Profile profile, RoleExecutor.Request request, Map<String, Object> artifact)
            throws Exception {
        boolean mustCheck = profile.enforceSchema() || "planner".equals(request.role())
                || "plan_reviewer".equals(request.role());
        if (!mustCheck || request.schemaFile() == null || !Files.isRegularFile(request.schemaFile())) {
            return List.of();
        }
        Object schema = Json.parse(Files.readString(request.schemaFile()));
        return Schema.validate(artifact, schema);
    }

    private static List<String> missingFields(Profile profile, Map<String, Object> artifact) {
        List<String> missing = new ArrayList<>();
        for (String field : profile.requiredArtifactFields()) {
            if (!artifact.containsKey(field)) missing.add(field);
        }
        return missing;
    }

    private static RoleExecutor.Result rejectedStaleArtifact(
            RoleExecutor.Request request, ProcessRunner.Result process, Duration duration,
            Map<String, Object> evidence, QuotaSignal.Detection retainedQuota,
            VendorAvailability.Detection retainedUnavailable, boolean retainedTurns) {
        RoleExecutor.Result quota = quotaFailure(process, duration, evidence, retainedQuota);
        if (quota != null) return quota;
        RoleExecutor.Result ceiling = turnCeilingFailure(request.profile(), process, duration, evidence, retainedTurns);
        if (ceiling != null) return ceiling;
        if (process.stalled()) {
            evidence.put("failure", "role_stalled");
            return new RoleExecutor.Result(false, "role_stalled", duration, process.stdout(), null, evidence);
        }
        if (process.timedOut()) {
            evidence.put("failure", "role_timeout");
            return new RoleExecutor.Result(false, "role_timeout", duration, process.stdout(), null, evidence);
        }
        RoleExecutor.Result unavailable = vendorUnavailableFailure(process, duration, evidence, retainedUnavailable);
        if (unavailable != null) return unavailable;
        evidence.put("failure", "role_command_failed");
        evidence.put("stderr_tail", tail(process.stderr(), 2000));
        evidence.put("stdout_tail", tail(process.stdout(), 2000));
        return new RoleExecutor.Result(false, "role_command_failed", duration, process.stdout(), null, evidence);
    }

    private static RoleExecutor.Result turnCeilingFailure(Profile profile, ProcessRunner.Result process,
                                                          Duration duration, Map<String, Object> evidence,
                                                          boolean exhausted) {
        if (!exhausted) return null;
        evidence.put("failure", "role_turns_exhausted");
        evidence.put("stderr_tail", tail(process.stderr(), 500));
        evidence.put("resolution", "the vendor stopped at its turn ceiling before "
                + "emitting an artifact. Raise --max-turns (or the vendor's equivalent) "
                + "on profile '" + profile.name() + "', or narrow the task: this diff "
                + "needed more steps to read than the profile allows.");
        return new RoleExecutor.Result(false, "role_turns_exhausted", duration, process.stdout(), null, evidence);
    }

    private static RoleExecutor.Result quotaFailure(ProcessRunner.Result process, Duration duration,
                                                    Map<String, Object> evidence,
                                                    QuotaSignal.Detection detection) {
        if (!detection.matched()) return null;
        evidence.put("failure", detection.roleCode());
        evidence.put("quota", detection.report());
        evidence.put("stderr_tail", tail(process.stderr(), 2000));
        evidence.put("stdout_tail", tail(process.stdout(), 2000));
        return new RoleExecutor.Result(false, detection.roleCode(), duration, process.stdout(), null, evidence);
    }

    private static RoleExecutor.Result vendorUnavailableFailure(ProcessRunner.Result process,
                                                                Duration duration,
                                                                Map<String, Object> evidence,
                                                                VendorAvailability.Detection detection) {
        if (!detection.matched()) return null;
        evidence.put("failure", detection.roleCode());
        evidence.put("vendor_unavailable", detection.report());
        evidence.put("stderr_tail", tail(process.stderr(), 2000));
        evidence.put("stdout_tail", tail(process.stdout(), 2000));
        return new RoleExecutor.Result(false, detection.roleCode(), duration, process.stdout(), null, evidence);
    }

    private static String stdoutTail(String stdout) {
        if (stdout == null || stdout.isEmpty()) return "";
        String redacted = redactAgentAnswers(stdout);
        return redacted.length() > 4000 ? redacted.substring(redacted.length() - 4000) : redacted;
    }

    private static String redactAgentAnswers(String stdout) {
        StringBuilder out = new StringBuilder(stdout.length());
        int start = 0;
        for (int index = 0; index < stdout.length(); index++) {
            char current = stdout.charAt(index);
            if (current != '\n' && current != '\r') continue;
            out.append(redactAgentMessageLine(stdout.substring(start, index)));
            out.append(current);
            if (current == '\r' && index + 1 < stdout.length() && stdout.charAt(index + 1) == '\n') {
                out.append('\n');
                index++;
            }
            start = index + 1;
        }
        if (start < stdout.length()) out.append(redactAgentMessageLine(stdout.substring(start)));
        return out.toString();
    }

    private static String redactAgentMessageLine(String line) {
        String trimmed = line.strip();
        if (!trimmed.startsWith("{") || !trimmed.contains("agent_message")) return line;
        Map<String, Object> event;
        try {
            event = Json.parseObject(trimmed);
        } catch (RuntimeException ignored) {
            return line;
        }
        if (!"item.completed".equals(event.get("type"))) return line;
        Object item = event.get("item");
        if (!(item instanceof Map<?, ?> map) || !"agent_message".equals(map.get("type"))) return line;
        if (!map.containsKey("text")) return line;
        Map<String, Object> copy = new LinkedHashMap<>(event);
        Map<String, Object> itemCopy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!"text".equals(String.valueOf(entry.getKey()))) {
                itemCopy.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        copy.put("item", itemCopy);
        return Json.write(copy);
    }

    private static String tail(String text, int limit) {
        if (text == null) return "";
        return text.length() <= limit ? text : text.substring(text.length() - limit);
    }
}
