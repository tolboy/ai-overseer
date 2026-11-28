package dev.oseer.planreview;

import dev.oseer.json.Json;
import dev.oseer.json.Schema;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Three-layer validator for external plan-review responses:
 * <ol>
 *   <li>Strict UTF-8 and RFC 8259 JSON decoding (single document, no duplicate keys, strict numbers).</li>
 *   <li>Structural schema validation against the run's saved schema plus all semantic rules that
 *       {@link Schema} cannot express (mutually exclusive verdict branches, non-blank strings,
 *       SHA-256 format, unique refs, and {@code maxLength} alongside {@code const}/{@code enum}).</li>
 *   <li>Run and assignment binding against the saved {@code assignment.json} and allowed
 *       {@code evidenceInventory}.</li>
 * </ol>
 */
public final class ReviewResponseValidator {

    public static final String LAYER_DECODE = "decode";
    public static final String LAYER_SCHEMA_SEMANTIC = "schema_semantic";
    public static final String LAYER_BINDING = "binding";

    public static final Set<String> SUPPORTED_SCHEMA_KEYWORDS = Set.of(
            "type", "const", "enum", "required", "properties",
            "additionalProperties", "items", "maxItems", "maxLength", "minimum");

    private static final Pattern SHA256_HEX = Pattern.compile("^[a-f0-9]{64}$");
    private static final Set<String> VERDICTS = Set.of("ACCEPT", "AMEND", "REJECT", "NEEDS_SPIKE", "ABSTAIN");
    private static final Set<String> SEVERITIES = Set.of("NONE", "LOW", "MEDIUM", "HIGH", "CRITICAL");
    private static final List<String> BRANCH_FIELDS = List.of("amendment", "objection", "abstention", "experiment");

    public record ExpectedAssignment(
            String assignmentId,
            String decisionId,
            String revisionHash,
            String rubricHash,
            String contextHash,
            Set<String> evidenceInventory) {}

    public record Result(
            boolean valid,
            String layer,
            Map<String, Object> parsed,
            List<String> errors) {

        static Result ok(Map<String, Object> parsed) {
            return new Result(true, null, parsed, List.of());
        }

        static Result fail(String layer, List<String> errors) {
            return new Result(false, layer, null, List.copyOf(errors));
        }
    }

    private ReviewResponseValidator() {}

    /** Validate raw UTF-8 response bytes across all three layers before any normalization. */
    public static Result validateRawBytes(byte[] rawUtf8, Object savedSchema, ExpectedAssignment expected) {
        Map<String, Object> parsed;
        try {
            parsed = Json.parseObjectStrictUtf8(rawUtf8);
        } catch (Json.JsonException invalid) {
            return Result.fail(LAYER_DECODE, List.of(invalid.getMessage()));
        }

        List<String> semanticErrors = validateStructureAndSemantics(parsed, savedSchema);
        if (!semanticErrors.isEmpty()) {
            return Result.fail(LAYER_SCHEMA_SEMANTIC, semanticErrors);
        }

        if (expected != null) {
            List<String> bindingErrors = validateBinding(parsed, expected);
            if (!bindingErrors.isEmpty()) {
                return Result.fail(LAYER_BINDING, bindingErrors);
            }
        }
        return Result.ok(parsed);
    }

    /** Layer 2: structural check against {@code savedSchema} plus full semantic contract rules. */
    @SuppressWarnings("unchecked")
    public static List<String> validateStructureAndSemantics(Map<String, Object> parsed, Object savedSchema) {
        List<String> errors = new ArrayList<>();
        if (savedSchema != null) {
            errors.addAll(Schema.validate(parsed, savedSchema));
            enforceConstEnumMaxLength(parsed, savedSchema, "", errors);
        }

        Object schemaVersion = parsed.get("schemaVersion");
        if (!(schemaVersion instanceof Long version) || version != 1L) {
            errors.add(".schemaVersion: must be integer 1");
        }

        requireNonBlankString(parsed, "assignmentId", 160, errors);
        requireNonBlankString(parsed, "decisionId", 80, errors);
        requireSha256(parsed, "revisionHash", errors);
        requireSha256(parsed, "rubricHash", errors);
        requireSha256(parsed, "contextHash", errors);
        requireNonBlankString(parsed, "reason", 4000, errors);

        String verdict = parsed.get("verdict") instanceof String v ? v : null;
        if (verdict == null || !VERDICTS.contains(verdict)) {
            errors.add(".verdict: must be one of " + VERDICTS);
        }

        String severity = parsed.get("severity") instanceof String s ? s : null;
        if (severity == null || !SEVERITIES.contains(severity)) {
            errors.add(".severity: must be one of " + SEVERITIES);
        }

        validateEvidenceRefsShape(parsed.get("evidenceRefs"), errors);

        if (verdict != null && VERDICTS.contains(verdict)) {
            validateVerdictBranches(parsed, verdict, errors);
        }

        return deduplicate(errors);
    }

    /** Layer 3: verify exact match with the saved run assignment and allowed evidence inventory. */
    public static List<String> validateBinding(Map<String, Object> parsed, ExpectedAssignment expected) {
        List<String> errors = new ArrayList<>();
        checkExactField(parsed, "assignmentId", expected.assignmentId(), errors);
        checkExactField(parsed, "decisionId", expected.decisionId(), errors);
        checkExactField(parsed, "revisionHash", expected.revisionHash(), errors);
        checkExactField(parsed, "rubricHash", expected.rubricHash(), errors);
        checkExactField(parsed, "contextHash", expected.contextHash(), errors);

        if (parsed.get("evidenceRefs") instanceof List<?> refs) {
            Set<String> allowed = expected.evidenceInventory() == null ? Set.of() : expected.evidenceInventory();
            for (int index = 0; index < refs.size(); index++) {
                Object item = refs.get(index);
                if (item instanceof String ref && !allowed.contains(ref)) {
                    errors.add(".evidenceRefs[" + index + "]: '" + ref
                            + "' is not in the run's allowed evidenceInventory " + allowed);
                }
            }
        }
        return errors;
    }

    /** Inspect a schema tree and return any keywords not enforced by {@link Schema}. */
    @SuppressWarnings("unchecked")
    public static List<String> unsupportedSchemaKeywords(Object schema) {
        List<String> unknown = new ArrayList<>();
        collectUnsupportedKeywords(schema, "", unknown);
        return unknown;
    }

    @SuppressWarnings("unchecked")
    private static void collectUnsupportedKeywords(Object schema, String pointer, List<String> unknown) {
        if (!(schema instanceof Map<?, ?> raw)) return;
        Map<String, Object> spec = (Map<String, Object>) raw;
        String at = pointer.isEmpty() ? "(root)" : pointer;
        for (String key : spec.keySet()) {
            if (!SUPPORTED_SCHEMA_KEYWORDS.contains(key)) {
                unknown.add(at + ": unsupported keyword '" + key + "'");
            }
        }
        if (spec.get("properties") instanceof Map<?, ?> props) {
            for (Map.Entry<?, ?> entry : props.entrySet()) {
                collectUnsupportedKeywords(entry.getValue(), pointer + "." + entry.getKey(), unknown);
            }
        }
        if (spec.get("items") != null) {
            collectUnsupportedKeywords(spec.get("items"), pointer + "[]", unknown);
        }
    }

    /**
     * {@link Schema#validate} returns early on {@code const} and {@code enum}, silently skipping
     * sibling constraints such as {@code maxLength}. Enforce {@code maxLength} everywhere.
     */
    @SuppressWarnings("unchecked")
    private static void enforceConstEnumMaxLength(Object value, Object schema, String pointer, List<String> errors) {
        if (!(schema instanceof Map<?, ?> raw)) return;
        Map<String, Object> spec = (Map<String, Object>) raw;
        String at = pointer.isEmpty() ? "(root)" : pointer;
        if ((spec.containsKey("const") || spec.containsKey("enum"))
                && value instanceof String text
                && spec.get("maxLength") instanceof Number max
                && text.length() > max.longValue()) {
            errors.add(at + ": longer than maxLength " + max.longValue() + " (" + text.length() + ")");
        }
        if (value instanceof Map<?, ?> obj && spec.get("properties") instanceof Map<?, ?> props) {
            for (Map.Entry<?, ?> entry : props.entrySet()) {
                String key = String.valueOf(entry.getKey());
                if (obj.containsKey(key)) {
                    enforceConstEnumMaxLength(obj.get(key), entry.getValue(), pointer + "." + key, errors);
                }
            }
        } else if (value instanceof List<?> list && spec.get("items") != null) {
            for (int index = 0; index < list.size(); index++) {
                enforceConstEnumMaxLength(list.get(index), spec.get("items"), pointer + "[" + index + "]", errors);
            }
        }
    }

    private static void validateEvidenceRefsShape(Object raw, List<String> errors) {
        if (!(raw instanceof List<?> refs)) {
            errors.add(".evidenceRefs: must be an array of strings");
            return;
        }
        if (refs.size() > 16) {
            errors.add(".evidenceRefs: more than maxItems 16 (" + refs.size() + ")");
        }
        Set<String> seen = new LinkedHashSet<>();
        for (int index = 0; index < refs.size(); index++) {
            Object item = refs.get(index);
            if (!(item instanceof String text)) {
                errors.add(".evidenceRefs[" + index + "]: expected string");
                continue;
            }
            if (text.isBlank()) {
                errors.add(".evidenceRefs[" + index + "]: must not be blank");
            }
            if (text.length() > 180) {
                errors.add(".evidenceRefs[" + index + "]: longer than maxLength 180 (" + text.length() + ")");
            }
            if (!seen.add(text)) {
                errors.add(".evidenceRefs[" + index + "]: duplicate entry '" + text + "'");
            }
        }
    }

    private static void validateVerdictBranches(Map<String, Object> parsed, String verdict, List<String> errors) {
        String requiredBranch = switch (verdict) {
            case "ACCEPT" -> null;
            case "AMEND" -> "amendment";
            case "REJECT" -> "objection";
            case "ABSTAIN" -> "abstention";
            case "NEEDS_SPIKE" -> "experiment";
            default -> null;
        };

        for (String field : BRANCH_FIELDS) {
            boolean present = parsed.containsKey(field);
            if (field.equals(requiredBranch)) {
                if (!present) {
                    errors.add("." + field + ": required when verdict is " + verdict);
                }
            } else if (present) {
                errors.add("." + field + ": forbidden when verdict is " + verdict);
            }
        }

        if ("AMEND".equals(verdict) && parsed.containsKey("amendment")) {
            requireNonBlankString(parsed, "amendment", 6000, errors);
        } else if ("REJECT".equals(verdict) && parsed.containsKey("objection")) {
            requireNonBlankString(parsed, "objection", 4000, errors);
        } else if ("ABSTAIN".equals(verdict) && parsed.containsKey("abstention")) {
            requireNonBlankString(parsed, "abstention", 2000, errors);
        } else if ("NEEDS_SPIKE".equals(verdict) && parsed.containsKey("experiment")) {
            validateExperiment(parsed.get("experiment"), errors);
        }
    }

    @SuppressWarnings("unchecked")
    private static void validateExperiment(Object raw, List<String> errors) {
        if (!(raw instanceof Map<?, ?> map)) {
            errors.add(".experiment: expected object");
            return;
        }
        Map<String, Object> experiment = (Map<String, Object>) map;
        Set<String> allowed = Set.of("hypothesis", "procedure", "criterion");
        for (String key : experiment.keySet()) {
            if (!allowed.contains(key)) {
                errors.add(".experiment: unsupported field '" + key + "'");
            }
        }
        requireNonBlankString(experiment, "hypothesis", 1500, errors, ".experiment");
        requireNonBlankString(experiment, "procedure", 2500, errors, ".experiment");
        requireNonBlankString(experiment, "criterion", 1500, errors, ".experiment");
    }

    private static void requireNonBlankString(Map<String, Object> map, String field, int maxLength, List<String> errors) {
        requireNonBlankString(map, field, maxLength, errors, "");
    }

    private static void requireNonBlankString(Map<String, Object> map, String field, int maxLength,
                                              List<String> errors, String prefix) {
        String at = prefix + "." + field;
        Object value = map.get(field);
        if (!(value instanceof String text)) {
            errors.add(at + ": must be a non-empty string");
            return;
        }
        if (text.isBlank()) {
            errors.add(at + ": must contain non-whitespace text");
        }
        if (text.length() > maxLength) {
            errors.add(at + ": longer than maxLength " + maxLength + " (" + text.length() + ")");
        }
    }

    private static void requireSha256(Map<String, Object> map, String field, List<String> errors) {
        String at = "." + field;
        Object value = map.get(field);
        if (!(value instanceof String text) || !SHA256_HEX.matcher(text).matches()) {
            errors.add(at + ": must be a 64-char lowercase hex SHA-256 digest");
        }
    }

    private static void checkExactField(Map<String, Object> parsed, String field, String expected, List<String> errors) {
        Object actual = parsed.get(field);
        if (!String.valueOf(expected).equals(actual)) {
            errors.add("." + field + ": expected '" + expected + "', got '" + actual + "'");
        }
    }

    private static List<String> deduplicate(List<String> errors) {
        return List.copyOf(new LinkedHashSet<>(errors));
    }
}
