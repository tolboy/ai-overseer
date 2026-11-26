package dev.oseer.execution;

import dev.oseer.config.Profile;
import dev.oseer.core.Maps;
import dev.oseer.json.Json;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Constant-space streaming parser for vendor CLI stdout/stderr protocols (JSONL event streams
 * and pretty-printed final envelopes), extracting artifacts, quota/availability diagnostics,
 * turn supersession state, and cost/token telemetry.
 */
final class CliProtocolParser {

    static final int MAX_PROTOCOL_CHARS = 4 * 1024 * 1024;

    /** Envelope keys vendors use for the model's answer, most specific first. */
    static final List<String> ENVELOPE_KEYS = List.of(
            "structuredOutput", "structured_output", "result", "output", "response", "content", "data", "text");

    record Protocol(
            Map<String, Object> envelope,
            Map<String, Object> agentMessage,
            long omittedObjects,
            QuotaSignal.Detection quota,
            boolean superseded,
            boolean turnFailed,
            VendorAvailability.Detection unavailable,
            boolean turnsExhausted) {}

    private CliProtocolParser() {}

    static Protocol readProtocol(Path streamFile, Map<String, Object> evidence,
                                 List<String> signatures, boolean stderr) throws IOException {
        ProtocolState result = new ProtocolState();
        ProtocolState tentative = new ProtocolState();
        long omitted = 0;
        StringBuilder object = new StringBuilder();
        StringBuilder line = new StringBuilder();
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        boolean oversized = false;
        boolean lineOversized = false;
        boolean lineCovered = false;
        boolean awaitingFirstKey = false;
        boolean protocolBoundary = true;
        boolean objectAuthoritative = true;
        try (Reader reader = new InputStreamReader(Files.newInputStream(streamFile), StandardCharsets.UTF_8)) {
            char[] chunk = new char[8192];
            int read;
            while ((read = reader.read(chunk)) >= 0) {
                for (int index = 0; index < read; index++) {
                    char current = chunk[index];
                    if (current == '\n' || current == '\r') {
                        protocolBoundary = true;
                        if (!lineCovered && !lineOversized
                                && !tentative.accept(line.toString().strip(), signatures)) {
                            tentative.diagnostic(line.toString(), stderr);
                        }
                        if (stderr) {
                            result.diagnostic(line.toString(), true);
                            result.quota = strongerQuota(result.quota,
                                    QuotaSignal.detect(signatures, "", line.toString()));
                        }
                        line.setLength(0);
                        lineCovered = false;
                        lineOversized = false;
                    } else if (!lineOversized) {
                        if (line.length() < MAX_PROTOCOL_CHARS) {
                            line.append(current);
                        } else if (stderr) {
                            result.diagnostic(line.toString(), true);
                            result.quota = strongerQuota(result.quota,
                                    QuotaSignal.detect(signatures, "", line.toString()));
                            line.delete(0, line.length() - 1024);
                            line.append(current);
                        } else {
                            line.setLength(0);
                            lineOversized = true;
                            tentative.envelope = null;
                            tentative.message = null;
                        }
                    }
                    if (depth == 0) {
                        if (current != '{') {
                            if (!Character.isWhitespace(current)) protocolBoundary = false;
                            continue;
                        }
                        objectAuthoritative = protocolBoundary;
                        result.merge(tentative);
                        tentative = new ProtocolState();
                        object.setLength(0);
                        oversized = false;
                        inString = false;
                        escaped = false;
                        awaitingFirstKey = true;
                    } else if (awaitingFirstKey && !Character.isWhitespace(current)) {
                        awaitingFirstKey = false;
                        if (current != '"' && current != '}') {
                            depth = 0;
                            object.setLength(0);
                            continue;
                        }
                    }
                    if (!oversized) {
                        if (object.length() == MAX_PROTOCOL_CHARS) {
                            oversized = true;
                            object.setLength(0);
                            omitted++;
                            result.envelope = null;
                            result.message = null;
                        } else {
                            object.append(current);
                        }
                    }
                    if (inString) {
                        if (escaped) escaped = false;
                        else if (current == '\\') escaped = true;
                        else if (current == '"') inString = false;
                    } else if (current == '"') {
                        inString = true;
                    } else if (current == '{') {
                        depth++;
                    } else if (current == '}') {
                        depth--;
                    }
                    if (depth != 0) continue;
                    if (oversized) {
                        tentative = new ProtocolState();
                        continue;
                    }
                    if (result.accept(object.toString(), signatures, objectAuthoritative)) {
                        lineCovered = true;
                        protocolBoundary = objectAuthoritative;
                    } else {
                        protocolBoundary = false;
                        result.merge(tentative);
                    }
                    tentative = new ProtocolState();
                }
            }
        }
        if (!lineCovered && !lineOversized && !tentative.accept(line.toString().strip(), signatures)) {
            tentative.diagnostic(line.toString(), stderr);
        }
        if (stderr) {
            result.diagnostic(line.toString(), true);
            result.quota = strongerQuota(result.quota, QuotaSignal.detect(signatures, "", line.toString()));
        }
        result.merge(tentative);
        if (result.envelopeAuthoritative && result.envelope != null && !isEventEnvelope(result.envelope)) {
            if ("result".equals(result.envelope.get("type"))
                    || result.envelope.containsKey("structuredOutput")
                    || result.envelope.containsKey("structured_output")
                    || ENVELOPE_KEYS.stream().anyMatch(result.envelope::containsKey)) {
                collectTelemetry(result.envelope, result.telemetry);
            }
        }
        evidence.putAll(result.telemetry);
        return new Protocol(result.envelope, result.message, omitted, result.quota,
                result.messageTurn >= 0 && result.turn > result.messageTurn, result.failed,
                result.unavailable, result.turnsExhausted);
    }

    static Map<String, Object> readArtifact(Map<String, Object> fromJsonl, Map<String, Object> envelope) {
        Map<String, Object> artifact = fromJsonl != null ? unwrap(fromJsonl) : unwrap(envelope);
        if (artifact == null || isEventEnvelope(artifact)) artifact = unwrap(envelope);
        if (artifact == null || isEventEnvelope(artifact)) return null;
        return artifact;
    }

    static QuotaSignal.Detection strongerQuota(QuotaSignal.Detection first, QuotaSignal.Detection second) {
        if (!first.matched()) return second;
        if (!second.matched()) return first;
        if (first.rateLimited() != second.rateLimited()) return first.rateLimited() ? second : first;
        if (!"structured_error_event".equals(first.detectedBy())
                && "structured_error_event".equals(second.detectedBy())) return second;
        return first;
    }

    static boolean turnsExhausted(String stdout, String stderr) {
        String haystack = ((stderr == null ? "" : stderr) + "\n" + stdoutTail(stdout))
                .toLowerCase(Locale.ROOT);
        return haystack.contains("max turns reached")
                || haystack.contains("maximum number of turns")
                || haystack.contains("max_turns exceeded")
                || haystack.contains("error_max_turns");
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

    static boolean earlierTurnSuperseded(String stdout) {
        if (stdout == null || stdout.isBlank()) return false;
        int turn = 0;
        int messageTurn = -1;
        for (String line : stdout.split("\\R")) {
            String trimmed = line.strip();
            if (!trimmed.startsWith("{")) continue;
            Map<String, Object> event;
            try {
                event = Json.parseObject(trimmed);
            } catch (Json.JsonException ignored) {
                continue;
            }
            if ("turn.started".equals(event.get("type"))) {
                turn++;
                continue;
            }
            if (agentMessage(event) != null) messageTurn = turn;
        }
        return messageTurn >= 0 && turn > messageTurn;
    }

    static Map<String, Object> extractJsonlAgentMessage(String stdout) {
        if (stdout == null || stdout.isBlank()) return null;
        Map<String, Object> last = null;
        for (String line : stdout.split("\\R")) {
            String trimmed = line.strip();
            if (!trimmed.startsWith("{")) continue;
            Map<String, Object> event;
            try {
                event = Json.parseObject(trimmed);
            } catch (Json.JsonException ignored) {
                continue;
            }
            Map<String, Object> parsed = agentMessage(event);
            if (parsed != null) last = parsed;
        }
        return last;
    }

    static Map<String, Object> agentMessage(Map<String, Object> event) {
        if (event == null || !"item.completed".equals(event.get("type"))) return null;
        Object item = event.get("item");
        if (!(item instanceof Map<?, ?> map) || !"agent_message".equals(map.get("type"))) return null;
        Object text = map.get("text");
        return text instanceof String body && !body.isBlank() ? Json.findLastObject(body) : null;
    }

    static boolean isEventEnvelope(Map<String, Object> candidate) {
        if (candidate == null) return true;
        Object type = candidate.get("type");
        if (!(type instanceof String name)) return false;
        return name.startsWith("turn.") || name.startsWith("thread.") || name.startsWith("item.")
                || "error".equals(name);
    }

    static Map<String, Object> unwrap(Map<String, Object> envelope) {
        if (envelope == null) return null;
        for (String key : ENVELOPE_KEYS) {
            Object inner = envelope.get(key);
            if (inner instanceof Map<?, ?> map) return unwrap(Maps.copyMap(map));
            if (inner instanceof String text) {
                Map<String, Object> reparsed = Json.findLastObject(text);
                if (reparsed != null) return unwrap(reparsed);
            }
        }
        return envelope;
    }

    static void noteModelMismatch(Profile profile, Map<String, Object> evidence) {
        Object reported = evidence.get("model_reported");
        String declared = profile.model();
        if (declared == null || declared.isBlank() || !(reported instanceof String actual)) return;
        if (actual.equals(declared)) return;
        Map<String, Object> mismatch = new LinkedHashMap<>();
        mismatch.put("declared", declared);
        mismatch.put("reported", actual);
        mismatch.put("note", "the profile declares one model and the vendor reported another. If the "
                + "profile's args do not pass {{model}} to the vendor's own flag, the declared name "
                + "is a label and the run used the CLI's default.");
        evidence.put("model_mismatch", mismatch);
    }

    static void collectTelemetry(Map<String, Object> envelope, Map<String, Object> evidence) {
        if (envelope == null || evidence == null) return;
        Object cost = Maps.firstNonNull(envelope, "total_cost_usd", "totalCostUsd", "cost_usd");
        if (cost instanceof Number number) evidence.put("cost_usd", number.doubleValue());
        Object turns = Maps.firstNonNull(envelope, "num_turns", "numTurns");
        if (turns instanceof Number number) evidence.put("num_turns", number.longValue());
        Object stop = Maps.firstNonNull(envelope, "stopReason", "stop_reason");
        if (stop != null) evidence.put("stop_reason", stop);
        Object session = Maps.firstNonNull(envelope, "sessionId", "session_id");
        if (session != null) evidence.put("session_id", session);
        if (envelope.get("usage") instanceof Map<?, ?> usage) {
            Map<String, Object> tokens = new LinkedHashMap<>();
            tokens.put("input", Maps.firstNonNull(usage, "input_tokens", "inputTokens"));
            tokens.put("output", Maps.firstNonNull(usage, "output_tokens", "outputTokens"));
            tokens.put("total", Maps.firstNonNull(usage, "total_tokens", "totalTokens"));
            evidence.put("tokens", tokens);
        }
        Object modelUsage = envelope.get("modelUsage");
        if (modelUsage instanceof Map<?, ?> map && !map.isEmpty()) {
            evidence.put("model_reported", map.keySet().iterator().next());
        }
    }

    private static final class ProtocolState {
        Map<String, Object> envelope;
        boolean envelopeAuthoritative;
        Map<String, Object> message;
        long turn;
        long messageTurn = -1;
        boolean failed;
        boolean turnsExhausted;
        VendorAvailability.Detection unavailable = VendorAvailability.detect("", "");
        final Map<String, Object> telemetry = new LinkedHashMap<>();
        QuotaSignal.Detection quota = QuotaSignal.detect(List.of(), "", "");

        boolean accept(String text, List<String> signatures) {
            return accept(text, signatures, true);
        }

        boolean accept(String text, List<String> signatures, boolean authoritative) {
            try {
                Map<String, Object> parsed = Json.parseObject(text);
                envelope = parsed;
                envelopeAuthoritative = authoritative;
                if (!authoritative) return true;
                Map<String, Object> answer = agentMessage(parsed);
                if ("turn.started".equals(parsed.get("type"))) turn++;
                if ("turn.failed".equals(parsed.get("type"))) failed = true;
                if (answer != null) {
                    message = answer;
                    messageTurn = turn;
                    failed = false;
                }
                if ("turn.completed".equals(parsed.get("type")) || "turn.failed".equals(parsed.get("type"))
                        || "error".equals(parsed.get("type")) || "result".equals(parsed.get("type"))
                        || (!isEventEnvelope(parsed) && (parsed.containsKey("structuredOutput")
                                || parsed.containsKey("structured_output")))) {
                    collectTelemetry(parsed, telemetry);
                }
                String canonical = Json.write(parsed);
                quota = strongerQuota(quota, QuotaSignal.detect(signatures, canonical, null));
                if (!unavailable.matched()) unavailable = VendorAvailability.detect(canonical, "");
                if (!QuotaSignal.structuredErrors(canonical).isEmpty()
                        || ("result".equals(parsed.get("type")) && Boolean.TRUE.equals(parsed.get("is_error")))) {
                    turnsExhausted |= CliProtocolParser.turnsExhausted(canonical, "");
                }
                return true;
            } catch (Json.JsonException ignored) {
                return false;
            }
        }

        void merge(ProtocolState other) {
            if (other.envelope != null) {
                envelope = other.envelope;
                envelopeAuthoritative = other.envelopeAuthoritative;
            }
            if (other.message != null) {
                message = other.message;
                messageTurn = turn + other.messageTurn;
                failed = other.failed;
            } else if (other.failed) {
                failed = true;
            }
            turn += other.turn;
            telemetry.putAll(other.telemetry);
            quota = strongerQuota(quota, other.quota);
            if (!unavailable.matched()) unavailable = other.unavailable;
            turnsExhausted |= other.turnsExhausted;
        }

        void diagnostic(String text, boolean stderr) {
            if (stderr && !unavailable.matched()) unavailable = VendorAvailability.detect("", text);
            turnsExhausted |= CliProtocolParser.turnsExhausted(stderr ? "" : text, stderr ? text : "");
        }
    }
}
