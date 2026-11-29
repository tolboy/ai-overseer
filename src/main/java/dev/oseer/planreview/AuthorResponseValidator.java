package dev.oseer.planreview;

import dev.oseer.json.Json;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Three-layer validator for Round-2 author reconciliation responses ({@code PLAN-01}):
 * <ol>
 *   <li>Strict RFC 8259 UTF-8 single-object JSON decoding (no duplicate keys or lax numbers).</li>
 *   <li>Structural &amp; semantic contract validation ({@code REVISE} vs {@code REBUT},
 *       structured responses addressing {@code PLAN-01}, non-blank Markdown changes on REVISE).</li>
 *   <li>Exact binding against {@code assignmentId}, {@code decisionId}, and {@code baseRevisionHash}.</li>
 * </ol>
 */
public final class AuthorResponseValidator {

    private static final Set<String> TOP_KEYS = Set.of(
            "schemaVersion", "assignmentId", "decisionId", "baseRevisionHash",
            "action", "responses", "revisedPlanMarkdown");
    private static final Set<String> ACTIONS = Set.of("REVISE", "REBUT");
    private static final Set<String> RESPONSE_KEYS = Set.of("findingId", "disposition", "rationale");
    private static final Set<String> DISPOSITIONS = Set.of("ACCEPTED", "REBUTTED", "PARTIALLY_ADDRESSED");

    public record ExpectedAuthorAssignment(
            String assignmentId,
            String decisionId,
            String baseRevisionHash) {}

    public record Result(
            boolean valid,
            String layer,
            List<String> errors,
            Map<String, Object> parsed) {}

    private AuthorResponseValidator() {}

    public static Result validateRawBytes(byte[] rawBytes, ExpectedAuthorAssignment expected,
                                          byte[] r1PlanBytes) {
        if (rawBytes == null || rawBytes.length == 0) {
            return new Result(false, "decode", List.of("author response is empty"), null);
        }
        Map<String, Object> parsed;
        try {
            parsed = Json.parseObjectStrictUtf8(rawBytes);
        } catch (Json.JsonException invalid) {
            return new Result(false, "decode", List.of(invalid.getMessage()), null);
        }

        List<String> semanticErrors = new ArrayList<>();
        for (String key : parsed.keySet()) {
            if (!TOP_KEYS.contains(key)) {
                semanticErrors.add("unknown top-level key: " + key);
            }
        }
        if (!(parsed.get("schemaVersion") instanceof Long v) || v != PlanReviewBundle.SCHEMA_VERSION) {
            semanticErrors.add("schemaVersion must be integer " + PlanReviewBundle.SCHEMA_VERSION);
        }
        requireNonBlankString(parsed, "assignmentId", 128, semanticErrors);
        requireNonBlankString(parsed, "decisionId", 64, semanticErrors);
        requireSha256(parsed, "baseRevisionHash", semanticErrors);

        String action = parsed.get("action") instanceof String s ? s : null;
        if (action == null || !ACTIONS.contains(action)) {
            semanticErrors.add("action must be one of " + ACTIONS);
        }

        boolean addressedDecision = false;
        Object rawResponses = parsed.get("responses");
        if (!(rawResponses instanceof List<?> list) || list.isEmpty()) {
            semanticErrors.add("responses must be a non-empty array");
        } else {
            for (int i = 0; i < list.size(); i++) {
                Object item = list.get(i);
                if (!(item instanceof Map<?, ?> map)) {
                    semanticErrors.add("responses[" + i + "] must be an object");
                    continue;
                }
                for (Object k : map.keySet()) {
                    if (!RESPONSE_KEYS.contains(String.valueOf(k))) {
                        semanticErrors.add("responses[" + i + "] has unknown key: " + k);
                    }
                }
                Object fid = map.get("findingId");
                if (!(fid instanceof String s) || s.isBlank()) {
                    semanticErrors.add("responses[" + i + "].findingId must be a non-blank string");
                } else if (expected.decisionId().equals(s)) {
                    addressedDecision = true;
                }
                Object disp = map.get("disposition");
                if (!(disp instanceof String d) || !DISPOSITIONS.contains(d)) {
                    semanticErrors.add("responses[" + i + "].disposition must be one of " + DISPOSITIONS);
                }
                Object rat = map.get("rationale");
                if (!(rat instanceof String r) || r.isBlank() || r.length() > 4000) {
                    semanticErrors.add("responses[" + i + "].rationale must be a non-blank string (<= 4000 chars)");
                }
            }
            if (!addressedDecision) {
                semanticErrors.add("responses must explicitly address findingId '" + expected.decisionId() + "'");
            }
        }

        boolean hasRevised = parsed.containsKey("revisedPlanMarkdown") && parsed.get("revisedPlanMarkdown") != null;
        if ("REVISE".equals(action)) {
            if (!(parsed.get("revisedPlanMarkdown") instanceof String md) || md.isBlank()) {
                semanticErrors.add("action REVISE requires non-blank revisedPlanMarkdown");
            } else {
                byte[] revisedBytes = md.getBytes(StandardCharsets.UTF_8);
                if (r1PlanBytes != null && PlanReviewBundle.sha256Hex(revisedBytes)
                        .equals(PlanReviewBundle.sha256Hex(r1PlanBytes))) {
                    semanticErrors.add("action REVISE requires revisedPlanMarkdown to differ from Round-1 plan");
                }
            }
        } else if ("REBUT".equals(action) && hasRevised) {
            semanticErrors.add("action REBUT must omit revisedPlanMarkdown");
        }

        if (!semanticErrors.isEmpty()) {
            return new Result(false, "schema", List.copyOf(semanticErrors), null);
        }

        List<String> bindingErrors = new ArrayList<>();
        if (!expected.assignmentId().equals(parsed.get("assignmentId"))) {
            bindingErrors.add("assignmentId mismatch: expected " + expected.assignmentId()
                    + ", got " + parsed.get("assignmentId"));
        }
        if (!expected.decisionId().equals(parsed.get("decisionId"))) {
            bindingErrors.add("decisionId mismatch: expected " + expected.decisionId()
                    + ", got " + parsed.get("decisionId"));
        }
        if (!expected.baseRevisionHash().equals(parsed.get("baseRevisionHash"))) {
            bindingErrors.add("baseRevisionHash mismatch: expected " + expected.baseRevisionHash()
                    + ", got " + parsed.get("baseRevisionHash"));
        }
        if (!bindingErrors.isEmpty()) {
            return new Result(false, "binding", List.copyOf(bindingErrors), null);
        }

        return new Result(true, "ok", List.of(), parsed);
    }

    private static void requireNonBlankString(Map<String, Object> map, String key, int maxLen, List<String> errors) {
        Object val = map.get(key);
        if (!(val instanceof String s) || s.isBlank() || s.length() > maxLen) {
            errors.add(key + " must be a non-blank string (<= " + maxLen + " chars)");
        }
    }

    private static void requireSha256(Map<String, Object> map, String key, List<String> errors) {
        Object val = map.get(key);
        if (!(val instanceof String s) || !s.matches("^[a-f0-9]{64}$")) {
            errors.add(key + " must be a 64-character lowercase hex SHA-256");
        }
    }
}
